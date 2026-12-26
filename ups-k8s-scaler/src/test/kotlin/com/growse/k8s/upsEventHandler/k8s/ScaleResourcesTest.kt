package com.growse.k8s.upsEventHandler.k8s

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.Configuration
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeout

private const val APPS = "/apis/apps/v1"
private const val APP = "$APPS/namespaces/ns/deployments/app"
private const val DB = "$APPS/namespaces/ns/statefulsets/db"

internal class ScaleResourcesTest :
    FunSpec({
      suspend fun scale(
          api: FakeK8sApi,
          direction: ScaleDirection = ScaleDirection.DOWN,
          maxAttempts: Int? = 3,
      ) = api.use {
        Configuration.setDefaultApiClient(ApiClient().setBasePath(api.url))
        withTimeout(10.seconds) {
          scaleK8sResourcesWithRetry(
              direction,
              maxAttempts = maxAttempts,
              initialRetryDelay = 10.milliseconds,
          )
        }
      }

      test("scaling down saves the original replica count in the same request") {
        val api =
            FakeK8sApi(deployments = listOf(workload("app", claimName = "data", specReplicas = 3)))
        scale(api) shouldBe true
        api.scaledPaths shouldContainExactly listOf(APP)
        api.scaleRequests shouldContainExactly listOf(patch(replicas = 0, savedReplicas = "\"3\""))
        api.contentTypes.single() shouldContain "application/merge-patch+json"
      }

      test("scaling up restores the original replica count and removes the saved one") {
        val app = workload("app", claimName = "data", specReplicas = 0, savedReplicas = "3")
        val api = FakeK8sApi(deployments = listOf(app))
        scale(api, ScaleDirection.UP) shouldBe true
        api.scaledPaths shouldContainExactly listOf(APP)
        api.scaleRequests shouldContainExactly listOf(patch(replicas = 3, savedReplicas = "null"))
      }

      test("scaling up leaves alone anything without a saved replica count") {
        val api =
            FakeK8sApi(
                deployments =
                    listOf(
                        workload("running", claimName = "data", specReplicas = 3),
                        workload("stopped", claimName = "data", specReplicas = 0),
                    ),
            )
        scale(api, ScaleDirection.UP) shouldBe true
        api.scaledPaths.shouldBeEmpty()
      }

      test("scaling up keeps the replicas of something that's already been scaled up") {
        val app = workload("app", claimName = "data", specReplicas = 2, savedReplicas = "3")
        val api = FakeK8sApi(deployments = listOf(app))
        scale(api, ScaleDirection.UP) shouldBe true
        api.scaleRequests shouldContainExactly listOf(patch(replicas = 2, savedReplicas = "null"))
      }

      test("scaling up restores something that no longer uses a matching claim") {
        val db = workload("db", specReplicas = 0, savedReplicas = "1")
        val api = FakeK8sApi(deployments = emptyList(), statefulSets = listOf(db))
        scale(api, ScaleDirection.UP) shouldBe true
        api.scaledPaths shouldContainExactly listOf(DB)
      }

      test("a failed scale request is retried") {
        val api = FakeK8sApi(scaleFailures = 2)
        scale(api, maxAttempts = null) shouldBe true
        api.scaleRequests shouldHaveSize 3
      }

      test("a failure to list resources is retried") {
        val api = FakeK8sApi(listFailures = 2)
        scale(api, maxAttempts = null) shouldBe true
        api.scaleRequests shouldHaveSize 1
      }

      test("retrying stops after the maximum number of attempts") {
        val api = FakeK8sApi(scaleFailures = Int.MAX_VALUE)
        scale(api, maxAttempts = 3) shouldBe false
        api.scaleRequests shouldHaveSize 3
      }

      test("a statefulset that's still terminating is scaled back up") {
        val db =
            workload(
                "db",
                claimName = "data",
                specReplicas = 0,
                statusReplicas = 1,
                savedReplicas = "1",
            )
        val api = FakeK8sApi(deployments = emptyList(), statefulSets = listOf(db))
        scale(api, ScaleDirection.UP) shouldBe true
        api.scaledPaths shouldContainExactly listOf(DB)
        api.scaleRequests.single() shouldContain "\"replicas\":1"
      }

      test("a workload that's already been scaled is left alone") {
        val app = workload("app", claimName = "data", specReplicas = 0, statusReplicas = 1)
        val api = FakeK8sApi(deployments = listOf(app))
        scale(api) shouldBe true
        api.scaledPaths.shouldBeEmpty()
      }

      test("a claim with the same name in another namespace doesn't match") {
        val api =
            FakeK8sApi(
                deployments = listOf(workload("app", namespace = "other", claimName = "data")),
                statefulSets = listOf(workload("db", namespace = "other", claimName = "data")),
            )
        scale(api) shouldBe true
        api.scaledPaths.shouldBeEmpty()
      }

      test("a statefulset that directly mounts a claim is scaled") {
        val db = workload("db", claimName = "data")
        val api = FakeK8sApi(deployments = emptyList(), statefulSets = listOf(db))
        scale(api) shouldBe true
        api.scaledPaths shouldContainExactly listOf(DB)
      }

      test("a statefulset with a claim template naming the storage class is scaled") {
        val db = workload("db", claimTemplate = "vol", templateStorageClass = "nas")
        val api = FakeK8sApi(deployments = emptyList(), statefulSets = listOf(db))
        scale(api) shouldBe true
        api.scaledPaths shouldContainExactly listOf(DB)
      }

      test("a statefulset with a claim template using the default storage class is scaled") {
        val api =
            FakeK8sApi(
                claims = listOf(claim("vol-db-0")),
                deployments = emptyList(),
                statefulSets = listOf(workload("db", claimTemplate = "vol")),
            )
        scale(api) shouldBe true
        api.scaledPaths shouldContainExactly listOf(DB)
      }

      test("a statefulset isn't matched by other storage classes, statefulsets or namespaces") {
        val api =
            FakeK8sApi(
                claims =
                    listOf(
                        claim("vol-db-0", storageClass = "local"),
                        claim("vol-db-extra-0"),
                        claim("vol-db-0", namespace = "other"),
                    ),
                deployments = emptyList(),
                statefulSets = listOf(workload("db", claimTemplate = "vol")),
            )
        scale(api) shouldBe true
        api.scaledPaths.shouldBeEmpty()
      }
    }) {
  /** A k8s API with some workloads to scale, that fails the first few requests it's given */
  class FakeK8sApi(
      scaleFailures: Int = 0,
      listFailures: Int = 0,
      claims: List<String> = listOf(claim("data")),
      deployments: List<String> = listOf(workload("app", claimName = "data")),
      statefulSets: List<String> = emptyList(),
  ) : AutoCloseable {
    val scaledPaths = CopyOnWriteArrayList<String>()
    val contentTypes = CopyOnWriteArrayList<String>()
    val scaleRequests = CopyOnWriteArrayList<String>()
    private val lists =
        mapOf(
            "/apis/storage.k8s.io/v1/storageclasses" to
                listOf("""{"metadata":{"name":"nas"},"provisioner":"test"}"""),
            "/api/v1/persistentvolumeclaims" to claims,
            "$APPS/statefulsets" to statefulSets,
            "$APPS/deployments" to deployments,
        )
    private val scaleFailuresLeft = AtomicInteger(scaleFailures)
    private val listFailuresLeft = AtomicInteger(listFailures)
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
          createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readAllBytes().decodeToString()
            val isScale = exchange.requestMethod == "PATCH"
            if (isScale) {
              scaledPaths.add(path)
              scaleRequests.add(body)
              contentTypes.add(exchange.requestHeaders.getFirst("Content-Type"))
            }
            val failuresLeft = if (isScale) scaleFailuresLeft else listFailuresLeft
            val response =
                when {
                  failuresLeft.getAndDecrement() > 0 -> null
                  isScale -> workload(path.substringAfterLast("/"))
                  else -> lists[path]?.let { "{\"items\":[${it.joinToString()}]}" }
                }
            val bytes = (response ?: "{}").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (response == null) 500 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
          }
          start()
        }
    val url = "http://localhost:${server.address.port}"

    override fun close() = server.stop(0)
  }
}

private fun patch(replicas: Int, savedReplicas: String) =
    """{"metadata":{"annotations":{"com.growse.k8s.nut/original-replicas":$savedReplicas}},"spec":{"replicas":$replicas}}"""

private fun claim(name: String, namespace: String = "ns", storageClass: String = "nas") =
    """
    {
      "metadata":{"name":"$name","namespace":"$namespace"},
      "spec":{"storageClassName":"$storageClass"}
    }
    """

/** JSON that's good enough to be either a deployment or a statefulset */
private fun workload(
    name: String,
    namespace: String = "ns",
    claimName: String? = null,
    claimTemplate: String? = null,
    templateStorageClass: String? = null,
    specReplicas: Int = 1,
    statusReplicas: Int = specReplicas,
    savedReplicas: String? = null,
): String {
  val volumes =
      claimName?.let { "{\"name\":\"v\",\"persistentVolumeClaim\":{\"claimName\":\"$it\"}}" } ?: ""
  val annotations = savedReplicas?.let { "\"com.growse.k8s.nut/original-replicas\":\"$it\"" } ?: ""
  val storageClass = templateStorageClass?.let { "\"storageClassName\":\"$it\"" } ?: ""
  val templates =
      claimTemplate?.let {
        ",\"volumeClaimTemplates\":[{\"metadata\":{\"name\":\"$it\"},\"spec\":{$storageClass}}]"
      } ?: ""
  return """
    {
      "metadata":{"name":"$name","namespace":"$namespace","annotations":{$annotations}},
      "spec":{
        "replicas":$specReplicas,
        "selector":{},
        "template":{"spec":{"containers":[{"name":"c"}],"volumes":[$volumes]}}
        $templates
      },
      "status":{"replicas":$statusReplicas}
    }
    """
}
