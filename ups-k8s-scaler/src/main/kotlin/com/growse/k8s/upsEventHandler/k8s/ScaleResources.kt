package com.growse.k8s.upsEventHandler.k8s

import io.kubernetes.client.common.KubernetesObject
import io.kubernetes.client.custom.V1Patch
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.apis.AppsV1Api
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.apis.StorageV1Api
import io.kubernetes.client.openapi.models.V1Deployment
import io.kubernetes.client.openapi.models.V1PodSpec
import io.kubernetes.client.openapi.models.V1StatefulSet
import io.kubernetes.client.util.PatchUtils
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
const val ORIGINAL_REPLICAS_ANNOTATION_KEY = "com.growse.k8s.nut/original-replicas"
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

/** The replica count that was saved when this was scaled down, if it was us that scaled it down */
private fun KubernetesObject.savedReplicas(): String? =
    metadata?.annotations?.get(ORIGINAL_REPLICAS_ANNOTATION_KEY)

/**
 * Works out what needs doing to scale something. Scaling down saves the current replica count, and
 * scaling up only restores things that have a saved count.
 *
 * This looks at the requested replicas in the spec, because the status lags behind and can still
 * count pods that are terminating.
 *
 * @return what to do, or null if there's nothing to do
 */
private fun Either<KubernetesObject, V1Deployment, V1StatefulSet>.planScaling(
    scaleDirection: ScaleDirection,
): ScalableThingWithScaleFunction? {
  val currentReplicas =
      when (this) {
        is Either.Left -> left.spec?.replicas
        is Either.Right -> right.spec?.replicas
      } ?: DEFAULT_REPLICAS
  return when (scaleDirection) {
    ScaleDirection.DOWN ->
        if (currentReplicas == 0) null
        else ScalableThingWithScaleFunction(this, currentReplicas, 0, currentReplicas)
    ScaleDirection.UP ->
        whichever().savedReplicas()?.let { saved ->
          // If something else has already scaled this up, then leave the replicas as they are and
          // just remove the saved count
          val desiredReplicas =
              if (currentReplicas > 0) currentReplicas else saved.toIntOrNull() ?: DEFAULT_REPLICAS
          ScalableThingWithScaleFunction(this, currentReplicas, desiredReplicas, null)
        }
  }
}

/**
 * Sets the replicas and the saved count in a single patch, so that nothing can end up scaled down
 * without a saved count
 */
private fun ScalableThingWithScaleFunction.applyTo(
    name: String,
    namespace: String,
    dryRun: Boolean,
) {
  val savedCount = replicasToSave?.let { "\"$it\"" }
  val patch =
      V1Patch(
          """{"metadata":{"annotations":{"$ORIGINAL_REPLICAS_ANNOTATION_KEY":$savedCount}},"spec":{"replicas":$desiredReplicas}}""",
      )
  val api = AppsV1Api()
  val dryRunValue = if (dryRun) "All" else null
  when (thing) {
    is Either.Left ->
        PatchUtils.patch(
            V1Deployment::class.java,
            {
              api.patchNamespacedDeployment(name, namespace, patch)
                  .dryRun(dryRunValue)
                  .buildCall(null)
            },
            V1Patch.PATCH_FORMAT_JSON_MERGE_PATCH,
            api.apiClient,
        )
    is Either.Right ->
        PatchUtils.patch(
            V1StatefulSet::class.java,
            {
              api.patchNamespacedStatefulSet(name, namespace, patch)
                  .dryRun(dryRunValue)
                  .buildCall(null)
            },
            V1Patch.PATCH_FORMAT_JSON_MERGE_PATCH,
            api.apiClient,
        )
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
            it.savedReplicas() != null ||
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
            deployment.savedReplicas() != null ||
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
      .mapNotNull { it.planScaling(scaleDirection) }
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
          if (scaleDirection == ScaleDirection.UP && it.desiredReplicas != it.currentReplicas) {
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
          it.applyTo(name, namespace, dryRun)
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
