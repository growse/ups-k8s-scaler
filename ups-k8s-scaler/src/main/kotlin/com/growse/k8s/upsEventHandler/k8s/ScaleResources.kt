package com.growse.k8s.upsEventHandler.k8s

import io.kubernetes.client.common.KubernetesObject
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.apis.AppsV1Api
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.apis.StorageV1Api
import io.kubernetes.client.openapi.models.V1Deployment
import io.kubernetes.client.openapi.models.V1ObjectMeta
import io.kubernetes.client.openapi.models.V1PodSpec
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
const val DEFAULT_REPLICAS = 1 // what k8s uses if the spec doesn't say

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

private data class NamespacedName(val namespace: String?, val name: String?)

/** Whether a pod in the given namespace directly mounts any of the claims */
private fun V1PodSpec?.mountsAnyOf(claims: Set<NamespacedName>, namespace: String?): Boolean =
    this?.volumes?.any { volume ->
      volume.persistentVolumeClaim?.let { NamespacedName(namespace, it.claimName) in claims }
          ?: false
    } ?: false

/**
 * Whether any of the claim templates use one of the storage classes. A template that relies on the
 * default storage class doesn't name it, so also look for the claims that were created from the
 * template, which are called `<template>-<statefulset>-<ordinal>`.
 */
private fun V1StatefulSet.hasClaimTemplateUsing(
    storageClassNames: List<String>,
    claims: Set<NamespacedName>,
): Boolean =
    spec?.volumeClaimTemplates?.any { template ->
      val claimPrefix = "${template.metadata?.name}-${metadata?.name}-"
      template.spec?.storageClassName in storageClassNames ||
          claims.any { claim ->
            claim.namespace == metadata?.namespace &&
                claim.name?.startsWith(claimPrefix) == true &&
                claim.name.removePrefix(claimPrefix).toIntOrNull() != null
          }
    } ?: false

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

  // all persistent volume claims using those storage classes
  val claims =
      CoreV1Api()
          .maybeListPersistentVolumeClaimForAllNamespaces()
          .getOrElse {
            logger.error(it) { "Unable to list PersistentVolumeClaims" }
            return false
          }
          .items
          .filter { storageClassNames.contains(it.spec?.storageClassName) }
          .mapNotNull { claim ->
            claim.metadata?.let { NamespacedName(it.namespace, it.name) }
          }
          .toSet()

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
            it.spec?.template?.spec.mountsAnyOf(claims, it.metadata?.namespace) ||
                it.hasClaimTemplateUsing(storageClassNames, claims)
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
                deployment.spec?.template?.spec.mountsAnyOf(claims, deployment.metadata?.namespace)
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
        // Compare against the requested replicas in the spec. The status lags behind, and can still
        // count pods that are terminating
        val desiredReplicas =
            when (scaleDirection) {
              ScaleDirection.UP -> 1
              ScaleDirection.DOWN -> 0
            }
        when (it) {
          is StatefulSet ->
              ScalableThingWithScaleFunction(
                  it,
                  it.right.spec?.replicas ?: DEFAULT_REPLICAS,
                  desiredReplicas,
              )
          is Deployment ->
              ScalableThingWithScaleFunction(
                  it,
                  it.left.spec?.replicas ?: DEFAULT_REPLICAS,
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
            "Scaling $fullyQualifiedName from ${it.currentReplicas} replicas=${it.desiredReplicas}"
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
