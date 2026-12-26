package com.growse.k8s.upsEventHandler

import ch.qos.logback.classic.Level
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.growse.k8s.upsEventHandler.k8s.ScaleDirection
import com.growse.k8s.upsEventHandler.k8s.checkK8sConnectivity
import com.growse.k8s.upsEventHandler.k8s.scaleK8sResourcesWithRetry
import com.growse.k8s.upsEventHandler.upsClient.Client
import com.growse.k8s.upsEventHandler.upsClient.SocketTransport
import io.kubernetes.client.openapi.Configuration
import io.kubernetes.client.util.Config
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory

private val logger = KotlinLogging.logger {}

const val DEFAULT_UPSD_PORT = 3493
const val ONE_SHOT_MAX_ATTEMPTS = 5

class Main : CliktCommand(name = "ups-k8s-scaler") {
  private val scaleDownImmediatelyOnPowerLoss: Boolean by
      option(
              help = "Scale down immediately when the UPS switches to OnBattery",
              envvar = "SCALE_DOWN_IMMEDIATELY_ON_POWER_LOSS",
          )
          .flag()
  private val scaleDownImmediately: Boolean by
      option(
              help = "Don't connect to upsd, just scale everything down and quit",
              envvar = "SCALE_DOWN_IMMEDIATELY",
          )
          .flag()
  private val scaleUpImmediately: Boolean by
      option(
              help = "Don't connect to upsd, just scale everything up and quit",
              envvar = "SCALE_UP_IMMEDIATELY",
          )
          .flag()
  private val upsdHostname: String by
      option(
              "-H",
              "--hostname",
              help = "Hostname of the remote upsd instance to connect to",
              envvar = "UPSD_HOSTNAME",
          )
          .default("localhost")
  private val upsdPort: Int by
      option(
              "-p",
              "--port",
              help = "Port of the remote upsd instance to connect to",
              envvar = "UPSD_PORT",
          )
          .int()
          .default(DEFAULT_UPSD_PORT)
  private val dryRun: Boolean by option(help = "Dry run scaling actions", envvar = "DRY_RUN").flag()
  private val debug: Boolean by option(help = "Enable debug logging", envvar = "DEBUG_LOG").flag()

  private suspend fun scaleOnce(direction: ScaleDirection) {
    if (!scaleK8sResourcesWithRetry(direction, dryRun, maxAttempts = ONE_SHOT_MAX_ATTEMPTS)) {
      throw ProgramResult(1)
    }
  }

  override fun run() {
    runBlocking {
      launch {
        (LoggerFactory.getLogger(ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger).level =
            if (debug) Level.DEBUG else Level.INFO
        logger.debug { "Debug logging enabled" }
        if (dryRun) {
          logger.warn { "Dry run mode enabled" }
        }
        try {
          Configuration.setDefaultApiClient(
              Config.defaultClient().apply {
                connectTimeout = 3.seconds.inWholeMilliseconds.toInt()
              },
          )
        } catch (e: Exception) {
          logger.error(e) { "Unable to init kubeconfig" }
          exitProcess(1)
        }
        if (scaleDownImmediately) {
          scaleOnce(ScaleDirection.DOWN)
        } else if (scaleUpImmediately) {
          scaleOnce(ScaleDirection.UP)
        } else {
          checkK8sConnectivity()
              .onFailure {
                logger.error(it) { "Unable to connect to k8s" }
                throw ProgramResult(1)
              }
              .onSuccess { logger.info { "Successfully connected to k8s" } }
          SocketTransport(upsdHostname, upsdPort.toUShort()).use {
            Client(
                    it,
                    mapOf(
                        Client.UPSStates.OnLine to
                            {
                              scaleK8sResourcesWithRetry(ScaleDirection.UP, dryRun)
                            },
                        (if (scaleDownImmediatelyOnPowerLoss) {
                          Client.UPSStates.OnBattery
                        } else {
                          Client.UPSStates.LowBattery
                        }) to { scaleK8sResourcesWithRetry(ScaleDirection.DOWN, dryRun) },
                    ),
                )
                .connect()
                .onSuccess { job ->
                  logger.info { "Monitor job started" }
                  job.join()
                  // Monitoring only stops if the connection is lost and can't be re-established
                  logger.error { "Stopped monitoring UPS" }
                  throw ProgramResult(1)
                }
                .onFailure { throwable ->
                  logger.error(throwable) { "Unable to monitor UPS" }
                  throw ProgramResult(1)
                }
          }
        }
      }
    }
  }
}

fun main(args: Array<String>): Unit = Main().main(args)
