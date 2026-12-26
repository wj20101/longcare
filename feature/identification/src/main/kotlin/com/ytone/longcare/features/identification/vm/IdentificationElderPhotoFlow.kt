package com.ytone.longcare.features.identification.vm

import androidx.lifecycle.SavedStateHandle
import com.ytone.longcare.common.diagnostics.DiagnosticCategory
import com.ytone.longcare.common.diagnostics.DiagnosticEventTracker
import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.feature.identification.R
import com.ytone.longcare.features.identification.domain.UploadElderPhotoUseCase
import com.ytone.longcare.features.identification.domain.UploadElderPhotoResult
import com.ytone.longcare.model.OrderKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class IdentificationElderPhotoFlow(
    private val scope: CoroutineScope,
    private val uploadElderPhotoUseCase: UploadElderPhotoUseCase,
    private val userSessionRepository: UserSessionRepository,
    private val savedState: SavedStateHandle,
    private val textResolver: ResourceTextResolver,
    private val onVerified: () -> Unit,
    private val showMessage: (String) -> Unit,
) {
    private val _photoUploadState = MutableStateFlow<PhotoUploadState>(PhotoUploadState.Initial)
    val state = _photoUploadState.asStateFlow()
    private val elderUpload = Mutex()

    private var bindingGeneration = userSessionRepository.sessionSnapshot.value.takeIf { it.user != null }?.generation
    private var bindingRequest: Deferred<Boolean>? = null
    private var bindingOrder: OrderKey? = null

    // UI callers await the same ViewModel child. Leaving RESUMED cancels only their await.
    suspend fun resume(order: OrderKey, retryRejected: Boolean = false): Boolean {
        val session = userSessionRepository.sessionSnapshot.value
        val task = synchronized(this) {
            if (session.user == null || (bindingGeneration != null && bindingGeneration != session.generation)) {
                throw CancellationException("Identification session changed")
            }
            bindingGeneration = session.generation
            val pending = state.value as? PhotoUploadState.Success
            if (pending?.order == order && canNavigate(pending)) return true
            bindingRequest?.takeIf { bindingOrder == order && !it.isCompleted } ?: run {
                bindingRequest?.cancel()
                bindingOrder = order
                scope.async(start = CoroutineStart.LAZY) {
                    performBinding(order, retryRejected, session.generation)
                }.also { bindingRequest = it }
            }
        }
        return task.await()
    }

    /** On re-entry the same Room record drives progress. A deliberate retry reuses the original JPEG. */
    private suspend fun performBinding(order: OrderKey, retryRejected: Boolean, generation: Long): Boolean = elderUpload.withLock {
        if (userSessionRepository.sessionSnapshot.value.generation != generation) throw CancellationException("Account changed")
        try {
            _photoUploadState.value = PhotoUploadState.Uploading
            val result = uploadElderPhotoUseCase.execute(order, retryRejected, generation)
            if (generation != userSessionRepository.sessionSnapshot.value.generation) throw CancellationException("Account changed")
            when (result) {
                UploadElderPhotoResult.NoPhoto -> {
                    _photoUploadState.value = PhotoUploadState.Initial
                    false
                }
                UploadElderPhotoResult.NeedsReview -> {
                    DiagnosticEventTracker.trackError(
                        category = DiagnosticCategory.IDENTIFICATION_PHOTO, event = "elder_photo_binding_unconfirmed",
                        description = "老人照片绑定结果待核对", extras = mapOf("orderId" to order.orderId, "planId" to order.planId),
                    )
                    _photoUploadState.value = PhotoUploadState.NeedsReview
                    true
                }
                is UploadElderPhotoResult.Success -> {
                    onVerified()
                    val consumed = savedState.get<Long>("elderPhotoNavigated") == result.photoId
                    _photoUploadState.value = if (consumed) PhotoUploadState.Initial else PhotoUploadState.Success(order, result.photoId, generation)
                    true
                }
                is UploadElderPhotoResult.Error -> {
                    DiagnosticEventTracker.trackError(
                        category = DiagnosticCategory.IDENTIFICATION_PHOTO, event = "elder_photo_upload_failure",
                        description = "身份认证老人照片上传失败",
                        extras = mapOf("orderId" to order.orderId, "planId" to order.planId,
                            "failureType" to result.failure::class.simpleName),
                    )
                    val message = textResolver.resolve(result.failure)
                    _photoUploadState.value = PhotoUploadState.Error(message)
                    showMessage(message)
                    true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val message = textResolver.text(R.string.identification_retry_later)
            _photoUploadState.value = PhotoUploadState.Error(message)
            showMessage(message)
            true
        }
    }

    fun canNavigate(result: PhotoUploadState.Success) =
        state.value == result && userSessionRepository.sessionSnapshot.value.generation == result.generation

    fun acknowledgeNavigation(result: PhotoUploadState.Success) {
        if (!canNavigate(result)) return
        savedState["elderPhotoNavigated"] = result.photoId
        reset()
    }

    fun reset() { _photoUploadState.value = PhotoUploadState.Initial }
}
