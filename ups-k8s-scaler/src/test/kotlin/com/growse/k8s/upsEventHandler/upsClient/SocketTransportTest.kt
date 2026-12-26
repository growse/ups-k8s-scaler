package com.growse.k8s.upsEventHandler.upsClient

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

internal class SocketTransportTest :
    FunSpec({
      fun server() = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply { soTimeout = 5000 }

      fun transportTo(server: ServerSocket) =
          SocketTransport(server.inetAddress.hostAddress, server.localPort.toUShort())

      test("it can reconnect after the remote end closes the connection") {
        server().use { server ->
          transportTo(server).use { transport ->
            transport.connect()
            server.accept().close()
            shouldThrow<IOException> { transport.readLine() }
            transport.isConnected shouldBe false

            transport.connect()
            transport.isConnected shouldBe true
            server.accept().use { remote ->
              transport.writeLine("hello")
              remote.getInputStream().bufferedReader().readLine() shouldBe "hello"
              remote.getOutputStream().write("world\n".toByteArray())
              transport.readLine() shouldBe "world"
            }
          }
        }
      }

      test("it isn't connected if the connection is refused") {
        val server = server()
        val transport = transportTo(server)
        server.close()
        shouldThrow<IOException> { transport.connect() }
        transport.isConnected shouldBe false
      }
    })
