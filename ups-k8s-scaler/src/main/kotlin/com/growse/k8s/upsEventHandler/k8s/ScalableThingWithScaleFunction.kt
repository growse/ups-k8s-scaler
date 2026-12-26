package com.growse.k8s.upsEventHandler.k8s

import io.kubernetes.client.common.KubernetesObject
import io.kubernetes.client.openapi.models.V1Deployment
import io.kubernetes.client.openapi.models.V1StatefulSet

/**
 * Something to be scaled
 *
 * @property replicasToSave the replica count to save on the resource, or null to remove a saved one
 */
data class ScalableThingWithScaleFunction(
    val thing: Either<KubernetesObject, V1Deployment, V1StatefulSet>,
    val currentReplicas: Int,
    val desiredReplicas: Int,
    val replicasToSave: Int?,
)
