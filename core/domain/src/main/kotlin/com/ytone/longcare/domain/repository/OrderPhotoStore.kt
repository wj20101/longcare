package com.ytone.longcare.domain.repository

import com.ytone.longcare.model.ElderPhotoBinding
import com.ytone.longcare.model.OrderImageEntity
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.OrderPhotoTarget

class PhotoPlanUnconfirmed : IllegalStateException("Photo plan could not be verified")

class PhotoLimitReached(val limit: Int) : IllegalStateException()

interface OrderPhotoOutput {
    suspend fun markShutter()
    /** The reserved CameraX operation was never invoked. */
    suspend fun cancelUnfiredShutter()
    suspend fun recordEncoding(size: Long, sha256: String)
}

interface OrderPhotoStore {
    /** Reserve before the shutter. The writer publishes a complete JPEG at this exact path. */
    suspend fun capture(target: OrderPhotoTarget, write: suspend OrderPhotoOutput.(outputPath: String) -> Unit): String?
    suspend fun elderPhoto(order: OrderKey): OrderImageEntity?
    suspend fun upload(photo: OrderImageEntity): String
    suspend fun queueBinding(photo: OrderImageEntity, key: String, generation: Long, retryRejected: Boolean): Boolean
    suspend fun startBinding(photo: OrderImageEntity, generation: Long)
    suspend fun finishBinding(photo: OrderImageEntity, result: ElderPhotoBinding)
}
