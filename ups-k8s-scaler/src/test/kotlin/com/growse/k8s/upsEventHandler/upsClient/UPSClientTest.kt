package com.growse.k8s.upsEventHandler.upsClient

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.result.shouldBeFailure
import io.kotest.matchers.result.shouldBeSuccess
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.IOException
import java.util.LinkedList
import java.util.Queue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

internal class UPSClientTest :
    FunSpec({
      test(
          "given a LIST UPS command, when the response is incomplete, an UnexpectedResultException is returned",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse = listOf("BEGIN LIST UPS", "UPS test \"Dummy\""),
                getStatusVarResponse = "NONSENSE",
            )
        val result = Client(transport, mapOf()).connect()
        result.shouldBeFailure()
        val exception = result.exceptionOrNull()
        exception.shouldBeInstanceOf<Client.UnexpectedResultException>()
        (exception as Client.UnexpectedResultException)
            .upsResponse
            .shouldBeInstanceOf<Client.UPSResponse.Timeout>()
      }

      test(
          "given a LIST UPS command, when the response is not a list, an UnexpectedResultException is returned",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse = listOf("PARP", "NONSENSE"),
                getStatusVarResponse = "NONSENSE",
            )
        val result = Client(transport, mapOf()).connect()
        result.shouldBeFailure()
        result.exceptionOrNull().shouldBeInstanceOf<Client.UnexpectedResultException>()
      }

      test(
          "given a LIST UPS command, when the response is a list but with no valid UPS entries in it, then a NoUpsFoundException is returned",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse = listOf("BEGIN LIST UPS", "NONSENSE", "END LIST UPS"),
                getStatusVarResponse = "NONSENSE",
            )
        val result = Client(transport, mapOf()).connect()
        result.shouldBeFailure()
        result.exceptionOrNull().shouldBeInstanceOf<Client.NoUPSFoundException>()
      }

      test(
          "given a LIST UPS command, when the response is an empty list, then a NoUpsFoundException is returned",
      ) {
        val transport = PretendTransport(getStatusVarResponse = "NONSENSE")
        val result = Client(transport, mapOf()).connect()
        result.shouldBeFailure()
        result.exceptionOrNull().shouldBeInstanceOf<Client.NoUPSFoundException>()
      }

      test(
          "given a UPS that's online, when the monitor is started, then the online callback is called",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse =
                    listOf(
                        "BEGIN LIST UPS",
                        "UPS test \"dummy\"",
                        "END LIST UPS",
                    ),
                upsName = "test",
                getStatusVarResponse = "VAR ups ups.status \"OL\"",
            )
        var onlineToggle = false
        var onbatteryToggle = false
        var lowBatteryToggle = false
        val result =
            Client(
                    transport,
                    mapOf(
                        Client.UPSStates.OnLine to { onlineToggle = true },
                        Client.UPSStates.OnBattery to { onbatteryToggle = true },
                        Client.UPSStates.LowBattery to { lowBatteryToggle = true },
                    ),
                    monitorDelay = 50.milliseconds,
                    maxReconnectAttempts = 0,
                )
                .connect()
        result.shouldBeSuccess()
        shouldNotThrowAny { result.getOrNull()?.join() }
        onlineToggle.shouldBeTrue()
        onbatteryToggle.shouldBeFalse()
        lowBatteryToggle.shouldBeFalse()
      }

      test(
          "given a UPS that's onbattery, when the monitor is started, then the onbattery callback is called",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse =
                    listOf(
                        "BEGIN LIST UPS",
                        "UPS test \"dummy\"",
                        "END LIST UPS",
                    ),
                upsName = "test",
                getStatusVarResponse = "VAR ups ups.status \"OB\"",
            )
        var onlineToggle = false
        var onbatteryToggle = false
        var lowBatteryToggle = false
        val result =
            Client(
                    transport,
                    mapOf(
                        Client.UPSStates.OnLine to { onlineToggle = true },
                        Client.UPSStates.OnBattery to { onbatteryToggle = true },
                        Client.UPSStates.LowBattery to { lowBatteryToggle = true },
                    ),
                    monitorDelay = 50.milliseconds,
                    maxReconnectAttempts = 0,
                )
                .connect()
        result.shouldBeSuccess()
        shouldNotThrowAny { result.getOrNull()?.join() }
        onlineToggle.shouldBeFalse()
        onbatteryToggle.shouldBeTrue()
        lowBatteryToggle.shouldBeFalse()
      }

      test(
          "given a UPS that's lowbattery, when the monitor is started, then the lowbattery callback is called",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse =
                    listOf(
                        "BEGIN LIST UPS",
                        "UPS test \"dummy\"",
                        "END LIST UPS",
                    ),
                upsName = "test",
                getStatusVarResponse = "VAR ups ups.status \"OB DISCHRG LB\"",
            )
        var onlineToggle = false
        var onbatteryToggle = false
        var lowBatteryToggle = false
        val result =
            Client(
                    transport,
                    mapOf(
                        Client.UPSStates.OnLine to { onlineToggle = true },
                        Client.UPSStates.OnBattery to { onbatteryToggle = true },
                        Client.UPSStates.LowBattery to { lowBatteryToggle = true },
                    ),
                    monitorDelay = 50.milliseconds,
                    maxReconnectAttempts = 0,
                )
                .connect()
        result.shouldBeSuccess()
        shouldNotThrowAny { result.getOrNull()?.join() }
        onlineToggle.shouldBeFalse()
        onbatteryToggle.shouldBeFalse()
        lowBatteryToggle.shouldBeTrue()
      }

      test(
          "given a UPS that's online, when the monitor is started and the status returns trailing characters, then the online callback is called",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse =
                    listOf(
                        "BEGIN LIST UPS",
                        "UPS test \"dummy\"",
                        "END LIST UPS",
                    ),
                upsName = "test",
                getStatusVarResponse = "VAR ups ups.status \"OL CHRG\"",
            )
        var onlineToggle = false
        var onbatteryToggle = false
        var lowBatteryToggle = false
        val result =
            Client(
                    transport,
                    mapOf(
                        Client.UPSStates.OnLine to { onlineToggle = true },
                        Client.UPSStates.OnBattery to { onbatteryToggle = true },
                        Client.UPSStates.LowBattery to { lowBatteryToggle = true },
                    ),
                    monitorDelay = 50.milliseconds,
                    maxReconnectAttempts = 0,
                )
                .connect()
        result.shouldBeSuccess()
        shouldNotThrowAny { result.getOrNull()?.join() }
        onlineToggle.shouldBeTrue()
        onbatteryToggle.shouldBeFalse()
        lowBatteryToggle.shouldBeFalse()
      }

      test(
          "given a UPS that's online, when the monitor is started and the status returns nonsense, then no callback is called",
      ) {
        val transport =
            PretendTransport(
                listUpsCommandResponse =
                    listOf(
                        "BEGIN LIST UPS",
                        "UPS test \"dummy\"",
                        "END LIST UPS",
                    ),
                upsName = "test",
                getStatusVarResponse = "NONSENSE",
            )
        var onlineToggle = false
        var onbatteryToggle = false
        var lowBatteryToggle = false
        val result =
            Client(
                    transport,
                    mapOf(
                        Client.UPSStates.OnLine to { onlineToggle = true },
                        Client.UPSStates.OnBattery to { onbatteryToggle = true },
                        Client.UPSStates.LowBattery to { lowBatteryToggle = true },
                    ),
                    monitorDelay = 50.milliseconds,
                    maxReconnectAttempts = 0,
                )
                .connect()
        result.shouldBeSuccess()
        shouldNotThrowAny { result.getOrNull()?.join() }
        onlineToggle.shouldBeFalse()
        onbatteryToggle.shouldBeFalse()
        lowBatteryToggle.shouldBeFalse()
      }

      /**
       * Runs a monitor through some statuses, with slow callbacks for the given states. Returns the
       * callbacks that started, and the ones that ran to completion.
       */
      suspend fun runThroughStatuses(
          statuses: List<String>,
          callbackStates: List<Client.UPSStates>,
          transport: SequenceTransport = SequenceTransport(statuses),
      ): Pair<List<Client.UPSStates>, List<Client.UPSStates>> {
        val started = CopyOnWriteArrayList<Client.UPSStates>()
        val completed = CopyOnWriteArrayList<Client.UPSStates>()
        val callbacks = callbackStates.associateWith { state ->
          suspend {
            started.add(state)
            delay(1.seconds)
            completed.add(state)
            Unit
          }
        }
        val result =
            Client(
                    transport,
                    callbacks,
                    monitorDelay = 50.milliseconds,
                    maxReconnectAttempts = 3,
                    initialReconnectDelay = 10.milliseconds,
                )
                .connect()
        result.shouldBeSuccess()
        result.getOrNull()?.join()
        return started to completed
      }

      val onLine = Client.UPSStates.OnLine
      val onBattery = Client.UPSStates.OnBattery
      val lowBattery = Client.UPSStates.LowBattery

      test("a low battery action isn't cancelled when the UPS flaps back to on battery") {
        runThroughStatuses(listOf("OB LB", "OB"), listOf(onLine, lowBattery)) shouldBe
            (listOf(lowBattery) to listOf(lowBattery))
      }

      test("a low battery action isn't restarted when the UPS returns to low battery") {
        runThroughStatuses(listOf("OB LB", "OB", "OB LB"), listOf(onLine, lowBattery)) shouldBe
            (listOf(lowBattery) to listOf(lowBattery))
      }

      test("an on battery action isn't cancelled when the battery becomes low") {
        runThroughStatuses(listOf("OB", "OB LB"), listOf(onLine, onBattery)) shouldBe
            (listOf(onBattery) to listOf(onBattery))
      }

      test("a low battery action is cancelled and replaced when the UPS comes back online") {
        runThroughStatuses(listOf("OB LB", "OL"), listOf(onLine, lowBattery)) shouldBe
            (listOf(lowBattery, onLine) to listOf(onLine))
      }

      test("an action carries on without restarting when the connection drops") {
        runThroughStatuses(
            listOf("OB LB", SequenceTransport.DISCONNECT, "OB LB"),
            listOf(onLine, lowBattery),
        ) shouldBe (listOf(lowBattery) to listOf(lowBattery))
      }

      test("a state change is noticed after reconnecting") {
        val statuses = listOf("OB", SequenceTransport.DISCONNECT, "OB LB")
        val transport = SequenceTransport(statuses, failedReconnects = 2)
        runThroughStatuses(statuses, listOf(onLine, lowBattery), transport) shouldBe
            (listOf(lowBattery) to listOf(lowBattery))
        transport.connections shouldBe 2
      }

      test("the connection is replaced after a timeout") {
        val statuses = listOf(SequenceTransport.TIMEOUT, "OB LB")
        val transport = SequenceTransport(statuses)
        runThroughStatuses(statuses, listOf(onLine, lowBattery), transport) shouldBe
            (listOf(lowBattery) to listOf(lowBattery))
        transport.connections shouldBe 2
      }

      test("failing to connect in the first place returns a failure") {
        val result = Client(SequenceTransport(emptyList()), mapOf()).connect()
        result.shouldBeFailure()
        result.exceptionOrNull().shouldBeInstanceOf<IOException>()
      }

      test("an action that never finishes is cancelled once the UPS has been disconnected") {
        var cancelled = false
        val callback = suspend {
          try {
            awaitCancellation()
          } finally {
            cancelled = true
          }
        }
        val result =
            Client(
                    SequenceTransport(listOf("OB LB")),
                    mapOf(lowBattery to callback),
                    monitorDelay = 50.milliseconds,
                    maxReconnectAttempts = 0,
                    disconnectGracePeriod = 500.milliseconds,
                )
                .connect()
        withTimeout(10.seconds) { result.getOrThrow().join() }
        cancelled.shouldBeTrue()
      }
    }) {
  /**
   * Serves each status in turn, and then disconnects and can't be reconnected. A status can also be
   * [DISCONNECT] or [TIMEOUT], to fail in that way instead.
   */
  class SequenceTransport(statuses: List<String>, private var failedReconnects: Int = 0) :
      Transport {
    private val remaining = LinkedList(statuses)
    private val responses = LinkedList<String>()
    var connections = 0
      private set

    override var isConnected = false
      private set

    override fun writeLine(line: String) {
      if (line == "LIST UPS") {
        responses.addAll(listOf("BEGIN LIST UPS", "UPS test \"dummy\"", "END LIST UPS"))
      } else {
        responses.add(remaining.remove())
      }
    }

    override fun readLine(): String {
      val response = responses.remove()
      if (response == DISCONNECT || remaining.isEmpty()) isConnected = false
      return when {
        response == DISCONNECT -> throw IOException("Disconnected")
        response == TIMEOUT -> throw Transport.TimeoutException()
        response.contains("UPS") -> response
        else -> "VAR test ups.status \"$response\""
      }
    }

    override fun connect() {
      if (remaining.isEmpty()) throw IOException("Nothing left")
      if (connections > 0 && failedReconnects-- > 0) throw IOException("Connection refused")
      connections++
      isConnected = true
    }

    override fun close() {
      isConnected = false
    }

    companion object {
      const val DISCONNECT = "DISCONNECT"
      const val TIMEOUT = "TIMEOUT"
    }
  }

  class PretendTransport(
      private val listUpsCommandResponse: List<String> =
          listOf(
              "BEGIN LIST UPS",
              "END LIST UPS",
          ),
      private val upsName: String = "",
      private val getStatusVarResponse: String,
  ) : Transport {
    private var connected = false
    private val responses: Queue<String> = LinkedList()

    override fun writeLine(line: String) {
      when (line.trim()) {
        "LIST UPS" -> {
          responses.run {
            clear()
            addAll(listUpsCommandResponse)
          }
        }
        "GET VAR $upsName ups.status" -> {
          responses.run {
            clear()
            add(getStatusVarResponse)
          }
          connected = false
        }
        else -> {}
      }
    }

    override fun readLine(): String {
      try {
        return responses.remove()
      } catch (_: Throwable) {
        throw Transport.TimeoutException()
      }
    }

    override val isConnected: Boolean
      get() = connected

    override fun connect() {
      connected = true
    }

    override fun close() {
      connected = false
    }
  }
}
