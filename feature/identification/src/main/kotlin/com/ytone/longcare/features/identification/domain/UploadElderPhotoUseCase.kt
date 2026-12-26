package com.ytone.longcare.features.identification.domain

import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.repository.PhotoPlanUnconfirmed
import com.ytone.longcare.domain.repository.OrderPhotoStore
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.model.ElderBindingResult
import com.ytone.longcare.model.ElderPhotoBinding
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.photoOwner
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

sealed interface UploadElderPhotoResult {
    data object NoPhoto : UploadElderPhotoResult
    data class Success(val photoId: Long) : UploadElderPhotoResult
    data object NeedsReview : UploadElderPhotoResult
    data class Error(val failure: UploadElderPhotoFailure) : UploadElderPhotoResult
}

sealed interface UploadElderPhotoFailure {
    data class ImageUpload(val detail: String?) : UploadElderPhotoFailure
    data class ServerRejected(val message: String?) : UploadElderPhotoFailure
    data object NetworkError : UploadElderPhotoFailure
}

class UploadElderPhotoUseCase @Inject constructor(
    private val photos: OrderPhotoStore,
    private val orders: OrderRepository,
    private val sessions: UserSessionRepository,
) {
    suspend fun execute(order: OrderKey, retryRejected: Boolean, generation: Long = sessions.sessionSnapshot.value.generation): UploadElderPhotoResult {
        val session = sessions.sessionSnapshot.value
        if (session.generation != generation) throw CancellationException("Elder photo session changed")
        val photo = try {
            photos.elderPhoto(order) ?: return UploadElderPhotoResult.NoPhoto
        } catch (_: PhotoPlanUnconfirmed) {
            return UploadElderPhotoResult.NeedsReview
        }
        fun checkSession() {
            if (session.user?.photoOwner() != photo.captureOwner || sessions.sessionSnapshot.value.generation != session.generation) {
                throw CancellationException("Elder photo session changed")
            }
        }
        checkSession()
        when (requireNotNull(photo.binding)) {
            ElderPhotoBinding.BOUND -> return UploadElderPhotoResult.Success(photo.id)
            ElderPhotoBinding.UNKNOWN -> return UploadElderPhotoResult.NeedsReview
            ElderPhotoBinding.QUEUED, ElderPhotoBinding.SENDING ->
                return orders.upUserStartImg(photo, requireNotNull(photo.cloudKey), session, false).forPhoto(photo.id)
            ElderPhotoBinding.REJECTED -> if (!retryRejected) {
                return UploadElderPhotoResult.Error(UploadElderPhotoFailure.ServerRejected(null))
            }
            ElderPhotoBinding.READY -> Unit
        }
        val key = try {
            photos.upload(photo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return UploadElderPhotoResult.Error(UploadElderPhotoFailure.ImageUpload(e.message))
        }
        checkSession()
        return orders.upUserStartImg(photo, key, session, retryRejected).forPhoto(photo.id)
    }

    private fun ElderBindingResult.forPhoto(photoId: Long): UploadElderPhotoResult = when (this) {
        ElderBindingResult.Success -> UploadElderPhotoResult.Success(photoId)
        is ElderBindingResult.Rejected -> UploadElderPhotoResult.Error(UploadElderPhotoFailure.ServerRejected(message))
        ElderBindingResult.NotSent -> UploadElderPhotoResult.Error(UploadElderPhotoFailure.NetworkError)
        ElderBindingResult.Unknown -> UploadElderPhotoResult.NeedsReview
    }
}
