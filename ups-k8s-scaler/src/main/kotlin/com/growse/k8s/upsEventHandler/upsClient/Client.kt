package com.growse.k8s.upsEventHandler.upsClient

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mu.KotlinLogging

/**
 * A client for a remote NUT instance that knows how to list available UPS devices, and then monitor
 * their status
 *
 * @property transport A [Transport] instance to handle the underlying network communication
 * @property callbackMap what to do when the UPS enters each state. States without a callback don't
 *   interrupt an action that's already running
 * @property monitorDelay how long to wait between polls of the UPS status
 * @property maxReconnectAttempts how many times in a row to try reconnecting to the UPS before
 *   giving up. Any running action carries on in the meantime
 * @property initialReconnectDelay how long to wait before the first reconnection attempt. This
 *   doubles with every attempt, up to [maxReconnectDelay]
 * @property disconnectGracePeriod how long a running action gets to finish after giving up on
 *   reconnecting. Actions can retry forever, and we shouldn't stay disconnected that long
 */
class Client(
    private val transport: Transport,
    private val callbackMap: Map<UPSStates, suspend () -> Unit>,
    private val monitorDelay: Duration = 2.seconds,
    private val maxReconnectAttempts: Int = 10,
    private val initialReconnectDelay: Duration = 1.seconds,
    private val disconnectGracePeriod: Duration = 5.minutes,
) {
  private val logger = KotlinLogging.logger {}
  private val maxReconnectDelay: Duration = 30.seconds

  /**
   * Sends a command to the UPS, and reads the response back.
   *
   * @param command the command to send
   * @return a parsed [UPSResponse] of what came back
   */
  private fun sendCommand(command: String): UPSResponse {
    return try {
      transport.writeLine(command)
      val first = transport.readLine()
      val responseLines =
          if (first.startsWith("BEGIN ")) {
            val lines = mutableListOf(first)
            while (!lines.last().startsWith("END ")) {
              lines.add(transport.readLine())
            }
            lines
          } else {
            listOf(first)
          }
      parseResponseLines(responseLines)
    } catch (e: Transport.TimeoutException) {
      logger.error(e) { "Timeout from socket" }
      parseResponseLines(listOf("TIMEOUT"))
    } catch (e: java.io.IOException) {
      logger.error(e) { "IO error communicating with UPS" }
      UPSResponse.NoResponse
    }
  }

  private val errorPrefix = "ERR "
  private val varPrefix = "VAR "
  private val varResponseTokenCount = 4
  private val timeoutString = "TIMEOUT"
  private val beginPrefix = "BEGIN "
  private val endPrefix = "END "

  /**
   * Converts a list of lines received from the transport into a [UPSResponse]. A single response
   * can be spread across multiple lines, or not, as the case may be.
   *
   * @param responseLines a list of lines to parse
   * @return a [UPSResponse] that represents the response back from the UPS
   */
  private fun parseResponseLines(responseLines: List<String>): UPSResponse {
    logger.trace { "Parsing UPS response: $responseLines" }
    return if (responseLines.isEmpty()) {
      UPSResponse.NoResponse
    } else if (responseLines.size == 1 && responseLines.first().startsWith(errorPrefix)) {
      UPSResponse.Error(responseLines.first().substring(errorPrefix.length))
    } else if (responseLines.size == 1 && responseLines.first() == timeoutString) {
      UPSResponse.Timeout
    } else if (
        responseLines.size == 1 &&
            responseLines.first().startsWith(varPrefix) &&
            responseLines.first().split(" ", limit = 4).size == varResponseTokenCount
    ) {
      responseLines.first().split(" ", limit = 4).let {
        UPSResponse.UPSVariable(it[2], it[3].removeSurrounding("\""))
      }
    } else if (
        responseLines.first().startsWith(beginPrefix) &&
            responseLines.last().startsWith(endPrefix) &&
            responseLines.first().substring(beginPrefix.length) ==
                responseLines.last().substring(endPrefix.length)
    ) {
      when (responseLines.first().substring(beginPrefix.length)) {
        "LIST UPS" -> {
          UPSResponse.UPSList(
              responseLines
                  .subList(1, responseLines.size - 1)
                  .map { it.split(" ", limit = 3) }
                  .filter { it.first() == "UPS" }
                  .map { UPS(it[1], if (it.size == 3) it[2].removeSurrounding("\"") else "") },
          )
        }
        else -> {
          UPSResponse.UnKnownResponse
        }
      }
    } else {
      UPSResponse.UnKnownResponse
    }
  }

  /**
   * Tries to reconnect the transport
   *
   * @return true if it's connected, false if it gave up
   */
  private suspend fun reconnect(): Boolean {
    var reconnectDelay = initialReconnectDelay
    for (attempt in 1..maxReconnectAttempts) {
      logger.warn {
        "Not connected to UPS, reconnecting in $reconnectDelay ($attempt/$maxReconnectAttempts)"
      }
      delay(reconnectDelay)
      try {
        transport.connect()
        logger.info { "Reconnected to UPS" }
        return true
      } catch (e: java.io.IOException) {
        logger.error(e) { "Unable to reconnect to UPS" }
      }
      reconnectDelay = (reconnectDelay * 2).coerceAtMost(maxReconnectDelay)
    }
    logger.error { "Lost connection to UPS, giving up" }
    return false
  }

  /**
   * Polls a UPS for its status. If it changes, do something
   *
   * @param ups the UPS instance to poll the status of
   */
  private suspend fun monitorUps(ups: UPS) {
    logger.info { "Monitoring UPS: $ups" }
    var previousState: UPSStates? = null
    var job: Job? = null
    var jobState: UPSStates? = null
    while (transport.isConnected || reconnect()) {
      delay(monitorDelay)
      logger.trace("Checking UPS status")
      when (val upsStateValue = getUPSStatus(ups.name)) {
        is UPSResponse.UPSVariable -> {
          when (val upsState = UPSStates.parse(upsStateValue.value)) {
            UPSStates.OnLine,
            UPSStates.OnBattery,
            UPSStates.LowBattery -> {
              if (previousState == null || previousState != upsState) {
                previousState = upsState
                logger.info { "UPS ${ups.name} changed state to ${upsStateValue.value}" }
                val callback = callbackMap[upsState]
                val alreadyRunning = jobState == upsState && job?.isActive == true
                if (callback != null && !alreadyRunning) {
                  job?.run {
                    if (this.isActive) {
                      logger.warn("Cancelling currently running scale task")
                      cancelAndJoin()
                    }
                  }
                  jobState = upsState
                  job = CoroutineScope(Dispatchers.Default).launch { callback() }
                }
              }
            }
            else -> {
              logger.error("Unable to parse ups status: ${upsStateValue.value}")
            }
          }
        }
        is UPSResponse.Timeout -> {
          // The connection might be dead, and if it isn't then the late response would get mistaken
          // for the response to the next command
          logger.warn { "Timed out polling UPS status, dropping the connection" }
          transport.close()
        }
        else -> {
          logger.error("Unexpected response from UPS status call: $upsStateValue")
        }
      }
    }
    job?.let {
      if (withTimeoutOrNull(disconnectGracePeriod) { it.join() } == null) {
        logger.warn {
          "Scale task still running $disconnectGracePeriod after disconnect, cancelling"
        }
        it.cancelAndJoin()
      }
    }
  }

  /**
   * Connects the underlying transport, grabs the list of UPS's from the remote instance and starts
   * monitoring one of them
   */
  suspend fun connect(): Result<Job> {
    try {
      transport.connect()
    } catch (e: java.io.IOException) {
      return Result.failure(e)
    }
    if (transport.isConnected) {
      logger.info { "Connected to UPS" }
      return when (val upsListResponse = listUps()) {
        is UPSResponse.UPSList -> {
          logger.info { "There are ${upsListResponse.upsList.size} UPS devices available" }
          if (upsListResponse.upsList.isNotEmpty()) {
            Result.success(
                CoroutineScope(Dispatchers.Default).launch {
                  monitorUps(upsListResponse.upsList.first())
                },
            )
          } else {
            Result.failure(NoUPSFoundException())
          }
        }
        else -> {
          Result.failure(UnexpectedResultException(upsListResponse))
        }
      }
    } else {
      return Result.failure(TransportNotConnectedException())
    }
  }

  private fun listUps() = sendCommand("LIST UPS")

  private fun getUPSStatus(name: String) =
      sendCommand("GET VAR ${name.filter { !it.isWhitespace() }} ups.status")

  /** All the things that can come back from a UPS that we might care about */
  sealed class UPSResponse {
    data class UPSList(val upsList: List<UPS>) : UPSResponse()

    data class Error(val name: String) : UPSResponse()

    data class UPSVariable(val name: String, val value: String) : UPSResponse()

    data object Timeout : UPSResponse()

    data object NoResponse : UPSResponse()

    data object UnKnownResponse : UPSResponse()
  }

  /**
   * A UPS!
   *
   * @property name the internal name that NUT uses to identify this UPS
   * @property description the description of what this is that NUT provides
   */
  data class UPS(val name: String, val description: String)

  /**
   * The various statuses that a UPS can be in that we care about
   *
   * @property statusCode the code used by NUT to represent the status
   */
  enum class UPSStates(val statusCode: String) {
    OnLine("OL"),
    OnBattery("OB"),
    LowBattery("LB"),
    ;

    companion object {
      private const val FORCED_SHUTDOWN_FLAG = "FSD"

      /**
       * Converts a NUT-represented status into an enum instance. A NUT status is a space-separated
       * set of flags, e.g. "OB DISCHRG LB", so every flag has to be considered.
       *
       * A forced shutdown (FSD) means power is about to be cut, so is treated as a low battery even
       * if the UPS is on line power. Otherwise, being on line power wins over a low battery, as the
       * battery is just recharging.
       *
       * @param arg the NUT-represented status to parse
       * @return An instance of [UPSStates], or null if the input couldn't be parsed
       */
      fun parse(arg: String): UPSStates? {
        val flags = arg.split(" ")
        return when {
          FORCED_SHUTDOWN_FLAG in flags -> LowBattery
          OnLine.statusCode in flags -> OnLine
          LowBattery.statusCode in flags -> LowBattery
          OnBattery.statusCode in flags -> OnBattery
          else -> null
        }
      }
    }
  }

  class NoUPSFoundException : Throwable("No UPS devices found")

  class TransportNotConnectedException : Throwable("Not connected to upsd")

  class UnexpectedResultException(val upsResponse: UPSResponse) : Throwable() {
    override val message: String
      get() = "Unexpected response from UPSD $upsResponse"
  }
}
