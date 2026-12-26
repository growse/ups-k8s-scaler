package com.growse.k8s.upsEventHandler.k8s

import io.kubernetes.client.common.KubernetesObject
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.apis.AppsV1Api
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.apis.StorageV1Api
import io.kubernetes.client.openapi.models.V1Deployment
import io.kubernetes.client.openapi.models.V1ObjectMeta
import io.kubernetes.client.openapi.models.V1Scale
import io.kubernetes.client.openapi.models.V1ScaleSpec
import io.kubernetes.client.openapi.models.V1StatefulSet
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import mu.KotlinLogging

typealias Deployment = Either.Left<KubernetesObject, V1Deployment, V1StatefulSet>

typealias StatefulSet = Either.Right<KubernetesObject, V1Deployment, V1StatefulSet>

const val STORAGE_CLASS_LABEL_SELECTOR: String = "com.growse.k8s.nut/scale-on-battery=true"
const val ORDER_LABEL_KEY = "com.growse.k8s.nut/scale-order"
const val DEFAULT_ORDER_VALUE = 50
const val ONLINE_DELAY_LABEL_KEY = "com.growse.k8s.nut/online-delay"
const val DEFAULT_ONLINE_DELAY = 1 // s

enum class ScaleDirection {
  UP,
  DOWN,
}

private val logger = KotlinLogging.logger {}

fun checkK8sConnectivity(): Result<Unit> =
    StorageV1Api().maybeListStorageClass(labelSelector = STORAGE_CLASS_LABEL_SELECTOR).map {}

/**
 * Scales everything, and keeps trying until it's all been accepted by the k8s API. Each attempt
 * looks up the resources afresh. Cancel the calling coroutine to give up early.
 *
 * @param maxAttempts how many times to try before giving up, or null to never give up
 * @return true if everything was scaled, false if it gave up
 */
suspend fun scaleK8sResourcesWithRetry(
    scaleDirection: ScaleDirection,
    dryRun: Boolean = false,
    maxAttempts: Int? = null,
    initialRetryDelay: Duration = 1.seconds,
    maxRetryDelay: Duration = 30.seconds,
): Boolean {
  var retryDelay = initialRetryDelay
  var attempt = 1
  while (true) {
    val succeeded =
        try {
          scaleK8sResources(scaleDirection, dryRun)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          logger.error(e) { "Unexpected error scaling $scaleDirection" }
          false
        }
    if (succeeded) {
      return true
    }
    if (maxAttempts != null && attempt >= maxAttempts) {
      logger.error { "Scaling $scaleDirection failed after $attempt attempts, giving up" }
      return false
    }
    logger.warn { "Scaling $scaleDirection attempt $attempt failed, retrying in $retryDelay" }
    delay(retryDelay)
    retryDelay = (retryDelay * 2).coerceAtMost(maxRetryDelay)
    attempt++
  }
}

/**
 * Makes a single attempt at scaling everything. A failure to scale one resource doesn't stop the
 * others from being scaled.
 *
 * @return true if everything was scaled, false if anything failed
 */
private suspend fun scaleK8sResources(scaleDirection: ScaleDirection, dryRun: Boolean): Boolean {
  var succeeded = true
  // names of storage classes that are maybe about to go away

  val storageClassNames =
      StorageV1Api()
          .maybeListStorageClass(labelSelector = STORAGE_CLASS_LABEL_SELECTOR)
          .getOrElse {
            logger.error(it) { "Unable to list StorageClassNames" }
            return false
          }
          .items
          .mapNotNull { storageClass -> storageClass.metadata?.name }

  yield()

  // all persistent volumes using those storage classes
  val persistentVolumesWithStorageClassNames =
      CoreV1Api()
          .maybeListPersistentVolumeClaimForAllNamespaces()
          .getOrElse {
            logger.error(it) { "Unable to list PersistentVolumeClaims" }
            return false
          }
          .items
          .filter { storageClassNames.contains(it.spec?.storageClassName) }
          .mapNotNull { it.metadata?.name }

  yield()

  // all StatefulSets with volume claims using those storage classes
  val statefulSetsWithVolumesUsingStorageClasses =
      AppsV1Api()
          .maybeListStatefulSetForAllNamespaces()
          .getOrElse {
            logger.error(it) { "Unable to list StatefulSets" }
            return false
          }
          .items
          .filter {
            it.spec?.volumeClaimTemplates?.any { v1PersistentVolumeClaim ->
              storageClassNames.contains(v1PersistentVolumeClaim.spec?.storageClassName)
            } ?: false
          }
          .map { StatefulSet(it) }

  yield()

  // all deployments using volumes that use those storage classes
  val deploymentsWithVolumesUsingStorageClasses =
      AppsV1Api()
          .maybeListDeploymentForAllNamespaces()
          .getOrElse {
            logger.error(it) { "Unable to list Deployments" }
            return false
          }
          .items
          .filter { deployment ->
            deployment.metadata?.labels?.containsKey(ORDER_LABEL_KEY) ?: false ||
                deployment.spec?.template?.spec?.volumes?.any {
                  persistentVolumesWithStorageClassNames.contains(
                      it.persistentVolumeClaim?.claimName,
                  )
                } ?: false
          }
          .map { Deployment(it) }

  yield()

  // Collect everything, sort in some sensible way, and then scale
  (statefulSetsWithVolumesUsingStorageClasses + deploymentsWithVolumesUsingStorageClasses)
      .sortedBy {
        // If we're going online, we need to do everything in reverse order
        when (scaleDirection) {
          ScaleDirection.UP -> -1
          ScaleDirection.DOWN -> 1
        } *
            (it.whichever().metadata?.labels?.get(ORDER_LABEL_KEY)?.toIntOrNull()
                ?: DEFAULT_ORDER_VALUE)
      }
      .map {
        val desiredReplicas =
            when (scaleDirection) {
              ScaleDirection.UP -> 1
              ScaleDirection.DOWN -> 0
            }
        when (it) {
          is StatefulSet ->
              ScalableThingWithScaleFunction(
                  it,
                  it.right.status?.replicas,
                  desiredReplicas,
              )
          is Deployment ->
              ScalableThingWithScaleFunction(
                  it,
                  it.left.status?.replicas,
                  desiredReplicas,
              )
        }
      }
      .filter { it.desiredReplicas != it.currentReplicas }
      .forEach {
        try {
          val metadata = it.thing.whichever().metadata
          val name = metadata?.name
          val namespace = metadata?.namespace
          val fullyQualifiedName = "$namespace/$name"
          if (name == null || namespace == null) {
            logger.error { "Skipping $fullyQualifiedName: missing name or namespace in metadata" }
            return@forEach
          }
          if (scaleDirection == ScaleDirection.UP) {
            val delay =
                metadata.labels?.get(ONLINE_DELAY_LABEL_KEY)?.toIntOrNull() ?: DEFAULT_ONLINE_DELAY
            logger.info { "Pausing for $delay seconds before scaling $fullyQualifiedName up" }
            if (!dryRun) {
              delay(delay.seconds)
            }
          }
          logger.info {
            "Scaling $fullyQualifiedName from ${it.currentReplicas ?: "unknown"} replicas=${it.desiredReplicas}"
          }
          val scale =
              V1Scale().apply {
                spec = V1ScaleSpec().replicas(it.desiredReplicas)
                // Leave out the resourceVersion, otherwise any change to the resource since it was
                // listed causes a conflict
                this.metadata = V1ObjectMeta().name(name).namespace(namespace)
              }
          when (it.thing) {
            is Either.Left<*, V1Deployment, *> -> {
              AppsV1Api()
                  .replaceNamespacedDeploymentScale(name, namespace, scale)
                  .dryRun(if (dryRun) "All" else null)
                  .execute()
            }
            is Either.Right<*, *, V1StatefulSet> -> {
              AppsV1Api()
                  .replaceNamespacedStatefulSetScale(name, namespace, scale)
                  .dryRun(if (dryRun) "All" else null)
                  .execute()
            }
          }
          yield()
        } catch (e: ApiException) {
          val metadata = it.thing.whichever().metadata
          logger.error(e) {
            "Unable to scale ${metadata?.namespace}/${metadata?.name}: ${e.responseBody}"
          }
          succeeded = false
        }
      }
  return succeeded
}
