package com.ytone.longcare.data.repository

import com.ytone.longcare.api.LongCareApiService
import com.ytone.longcare.domain.repository.OrderPhotoStore
import com.ytone.longcare.domain.repository.PhotoPlanUnconfirmed
import com.ytone.longcare.model.ElderBindingResult
import com.ytone.longcare.model.ElderPhotoBinding
import com.ytone.longcare.model.OrderImageEntity
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.UpUserStartImgParamModel
import com.ytone.longcare.model.UserSessionSnapshot
import com.ytone.longcare.model.photoOwner
import com.ytone.longcare.model.result.ApiResult
import com.ytone.longcare.network.interceptor.SinglePostAttempt
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The live writer owns the HTTP attempt. Only an uncommitted local receipt survives its completion in memory. */
internal class ElderPhotoSubmission(private val api: LongCareApiService, private val photos: OrderPhotoStore) {
    private val writers = ConcurrentHashMap<Long, CompletableDeferred<ElderBindingResult>>()
    private val unsavedReceipts = ConcurrentHashMap<Long, ElderBindingResult>()

    suspend fun submit(photo: OrderImageEntity, key: String, session: UserSessionSnapshot, retry: Boolean): ElderBindingResult {
        val owner = session.user?.photoOwner() ?: return ElderBindingResult.NotSent
        if (owner != photo.captureOwner) return ElderBindingResult.NotSent
        val writer = CompletableDeferred<ElderBindingResult>()
        writers.putIfAbsent(photo.id, writer)?.let { return it.await() }
        try {
            val pending = unsavedReceipts[photo.id]
            val result = when {
                pending != null -> persist(photo, pending)
                photo.binding == ElderPhotoBinding.QUEUED || photo.binding == ElderPhotoBinding.SENDING ->
                    recover(photo)
                else -> claimAndSend(photo, key, session.generation, retry, writer)
            }
            writer.complete(result)
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            writer.complete(ElderBindingResult.Unknown)
            return ElderBindingResult.Unknown
        } finally {
            writer.complete(ElderBindingResult.NotSent)
            writers.remove(photo.id, writer)
        }
    }

    private suspend fun claimAndSend(
        photo: OrderImageEntity, key: String, generation: Long, retry: Boolean, writer: CompletableDeferred<ElderBindingResult>,
    ): ElderBindingResult {
        val claimed = try {
            withContext(NonCancellable) { photos.queueBinding(photo, key, generation, retry) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: PhotoPlanUnconfirmed) {
            return ElderBindingResult.Unknown
        } catch (_: Exception) {
            return ElderBindingResult.NotSent
        }
        return if (claimed) dispatch(photo, key, generation, writer) else recover(photo)
    }

    private suspend fun recover(photo: OrderImageEntity): ElderBindingResult {
        val original = photos.elderPhoto(OrderKey(photo.orderId, requireNotNull(photo.capturePlanId)))
        if (original?.id != photo.id) return ElderBindingResult.Unknown
        return when (original.binding) {
            ElderPhotoBinding.BOUND -> ElderBindingResult.Success
            ElderPhotoBinding.QUEUED -> persist(photo, ElderBindingResult.NotSent)
            ElderPhotoBinding.SENDING -> persist(photo, ElderBindingResult.Unknown)
            ElderPhotoBinding.REJECTED -> ElderBindingResult.Rejected(null)
            ElderPhotoBinding.READY -> ElderBindingResult.NotSent
            else -> ElderBindingResult.Unknown
        }
    }

    private suspend fun dispatch(
        photo: OrderImageEntity, key: String, generation: Long, writer: CompletableDeferred<ElderBindingResult>,
    ): ElderBindingResult {
        val attempt = SinglePostAttempt(requireNotNull(photo.captureOwner), generation) { photos.startBinding(photo, generation) }
        var receipt: ElderBindingResult? = null
        try {
            currentCoroutineContext().ensureActive()
            val response = try {
                api.upUserStartImg(UpUserStartImgParamModel(photo.orderId, listOf(key)), attempt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The write boundary below distinguishes a local failure from a lost receipt.
                null
            }
            receipt = when {
                !attempt.closeForWrites() -> ElderBindingResult.NotSent
                response is ApiResult.Success -> ElderBindingResult.Success
                response is ApiResult.Failure && response.definitelyRejected() -> ElderBindingResult.Rejected(response.message)
                else -> ElderBindingResult.Unknown
            }
        } finally {
            withContext(NonCancellable) {
                val sent = attempt.closeForWrites()
                val outcome = receipt ?: if (sent) ElderBindingResult.Unknown else ElderBindingResult.NotSent
                writer.complete(persist(photo, outcome))
            }
        }
        return writer.await()
    }

    private suspend fun persist(photo: OrderImageEntity, receipt: ElderBindingResult): ElderBindingResult {
        val state = when (receipt) {
            ElderBindingResult.Success -> ElderPhotoBinding.BOUND
            ElderBindingResult.NotSent, is ElderBindingResult.Rejected -> ElderPhotoBinding.REJECTED
            ElderBindingResult.Unknown -> ElderPhotoBinding.UNKNOWN
        }
        unsavedReceipts[photo.id] = receipt
        return try {
            photos.finishBinding(photo, state)
            unsavedReceipts.remove(photo.id, receipt)
            receipt
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (state == ElderPhotoBinding.REJECTED) receipt else ElderBindingResult.Unknown
        }
    }
}
