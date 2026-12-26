package com.growse.k8s.upsEventHandler.k8s

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.Configuration
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

internal class ScaleResourcesTest :
    FunSpec({
      suspend fun scaleDown(api: FakeK8sApi, maxAttempts: Int? = 3) = api.use {
        Configuration.setDefaultApiClient(ApiClient().setBasePath(api.url))
        scaleK8sResourcesWithRetry(
            ScaleDirection.DOWN,
            maxAttempts = maxAttempts,
            initialRetryDelay = 10.milliseconds,
        )
      }

      test("a scale request doesn't include the resourceVersion") {
        val api = FakeK8sApi()
        scaleDown(api) shouldBe true
        api.scaleRequests shouldHaveSize 1
        api.scaleRequests.single() shouldContain "\"replicas\":0"
        api.scaleRequests.single() shouldNotContain "resourceVersion"
      }

      test("a failed scale request is retried") {
        val api = FakeK8sApi(scaleFailures = 2)
        scaleDown(api, maxAttempts = null) shouldBe true
        api.scaleRequests shouldHaveSize 3
      }

      test("a failure to list resources is retried") {
        val api = FakeK8sApi(listFailures = 2)
        scaleDown(api, maxAttempts = null) shouldBe true
        api.scaleRequests shouldHaveSize 1
      }

      test("retrying stops after the maximum number of attempts") {
        val api = FakeK8sApi(scaleFailures = Int.MAX_VALUE)
        scaleDown(api, maxAttempts = 3) shouldBe false
        api.scaleRequests shouldHaveSize 3
      }
    }) {
  /** A k8s API with a single deployment to scale, that fails the first few requests it's given */
  class FakeK8sApi(scaleFailures: Int = 0, listFailures: Int = 0) : AutoCloseable {
    val scaleRequests = CopyOnWriteArrayList<String>()
    private val scaleFailuresLeft = AtomicInteger(scaleFailures)
    private val listFailuresLeft = AtomicInteger(listFailures)
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
          createContext("/") { exchange ->
            val body = exchange.requestBody.readAllBytes().decodeToString()
            val isScale = exchange.requestMethod == "PUT"
            if (isScale) scaleRequests.add(body)
            val failuresLeft = if (isScale) scaleFailuresLeft else listFailuresLeft
            val response =
                if (failuresLeft.getAndDecrement() > 0) null
                else responses[exchange.requestURI.path]
            val bytes = (response ?: "{}").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (response == null) 500 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
          }
          start()
        }
    val url = "http://localhost:${server.address.port}"

    override fun close() = server.stop(0)

    private companion object {
      val responses =
          mapOf(
              "/apis/storage.k8s.io/v1/storageclasses" to
                  """{"items":[{"metadata":{"name":"nas"},"provisioner":"test"}]}""",
              "/api/v1/persistentvolumeclaims" to
                  """{"items":[{"metadata":{"name":"data","namespace":"ns"},"spec":{"storageClassName":"nas"}}]}""",
              "/apis/apps/v1/statefulsets" to """{"items":[]}""",
              "/apis/apps/v1/deployments" to
                  """
                  {"items":[{
                    "metadata":{"name":"app","namespace":"ns","resourceVersion":"123"},
                    "spec":{
                      "selector":{},
                      "template":{"spec":{
                        "containers":[{"name":"app"}],
                        "volumes":[{"name":"data","persistentVolumeClaim":{"claimName":"data"}}]
                      }}
                    },
                    "status":{"replicas":1}
                  }]}
                  """
                      .trimIndent(),
              "/apis/apps/v1/namespaces/ns/deployments/app/scale" to
                  """{"metadata":{"name":"app","namespace":"ns"},"spec":{"replicas":0}}""",
          )
    }
  }
}
