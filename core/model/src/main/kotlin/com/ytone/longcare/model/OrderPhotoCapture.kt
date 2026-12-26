package com.ytone.longcare.model

import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
data class OrderPhotoTarget(
    val order: OrderKey,
    val type: ImageType,
    val owner: String,
    val captureId: String = UUID.randomUUID().toString(),
)

data class OrderCameraRequest(val watermark: WatermarkData, val target: OrderPhotoTarget)

fun User.photoOwner(): String = "${companyId}:${accountId}:${userId}"

enum class ElderPhotoBinding { READY, QUEUED, SENDING, UNKNOWN, REJECTED, BOUND }

sealed interface ElderBindingResult {
    data object Success : ElderBindingResult
    data class Rejected(val message: String?) : ElderBindingResult
    data object NotSent : ElderBindingResult
    data object Unknown : ElderBindingResult
}
