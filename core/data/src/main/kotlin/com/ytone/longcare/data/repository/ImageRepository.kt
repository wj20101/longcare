package com.ytone.longcare.data.repository

import android.net.Uri
import com.ytone.longcare.common.constants.CosConstants
import com.ytone.longcare.common.diagnostics.DiagnosticCategory
import com.ytone.longcare.common.diagnostics.DiagnosticEventTracker
import com.ytone.longcare.common.utils.logE
import com.ytone.longcare.common.image.UnifiedImagePipeline
import com.ytone.longcare.core.common.di.IoDispatcher
import com.ytone.longcare.data.database.dao.OrderImageDao
import com.ytone.longcare.data.database.entity.PhotoFileState
import com.ytone.longcare.data.database.entity.OrderImageEntityDb
import com.ytone.longcare.data.database.entity.toModel
import com.ytone.longcare.domain.cos.repository.CosRepository
import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.domain.repository.OrderPhotoStore
import com.ytone.longcare.domain.repository.OrderPhotoOutput
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.domain.system.ServicePhotoConfigProvider
import com.ytone.longcare.domain.repository.OrderPhotoCheckout
import com.ytone.longcare.domain.repository.UnconfirmedCheckout
import com.ytone.longcare.model.CheckoutPreparation
import com.ytone.longcare.model.CheckoutReceipt
import com.ytone.longcare.model.PhotoAccount
import com.ytone.longcare.model.PhotoCheckout
import com.ytone.longcare.model.photoAccount
import com.ytone.longcare.model.ElderPhotoBinding
import com.ytone.longcare.model.ImageType
import com.ytone.longcare.model.ImageUploadStatus
import com.ytone.longcare.model.OrderImageEntity
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.OrderPhotoTarget
import com.ytone.longcare.model.UploadParams
import com.ytone.longcare.model.photoOwner
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class ImageRepository @Inject constructor(
    private val orderImageDao: OrderImageDao,
    private val imagePipeline: UnifiedImagePipeline,
    private val sessions: UserSessionRepository,
    private val config: ServicePhotoConfigProvider,
    private val cos: CosRepository,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : OrderImageRepository, OrderPhotoStore, OrderPhotoCheckout {
    // A live writer owns its reservation until finalization. Recovery only inspects abandoned writes.
    private val fileLock = Mutex()
    private val uploadLock = Mutex()
    private val requestRecovery = Mutex()
    private var requestsRecovered = false
    @Volatile private var cleanupAccount: PhotoAccount? = null
    private data class UnwrittenReceipt(val checkout: PhotoCheckout, val receipt: CheckoutReceipt)
    private val localReceipts = ConcurrentHashMap<Pair<String, OrderKey>, UnwrittenReceipt>()
    private val receiptWrites = Mutex()
    private val liveCheckouts = MutableStateFlow(emptySet<String>())

    // Run before any claim in this process, so a live network call can never be mistaken for a dead one.
    private suspend fun recoverInterruptedRequests() {
        requestRecovery.withLock {
            if (!requestsRecovered) {
                orderImageDao.recoverInterruptedRequests()
                requestsRecovered = true
            }
        }
        resumePendingRemovals()
    }

    // Completed orders often never open again. Resume only this login's committed removals.
    override suspend fun resumePendingRemovals() {
        val account = currentAccount() ?: return
        if (cleanupAccount == account) return
        fileLock.withLock {
            if (cleanupAccount == account || currentAccount() != account) return
            try {
                for (row in orderImageDao.pendingRemovals(account.owner)) {
                    if (currentAccount() != account) return
                    settleFile(row)
                }
                cleanupAccount = account
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logE("Could not resume pending photo cleanup", throwable = error)
            }
        }
    }

    override fun currentAccount(): PhotoAccount? = sessions.sessionSnapshot.value.photoAccount()

    private fun requireOwner(owner: String?, generation: Long = sessions.sessionSnapshot.value.generation) {
        val session = sessions.sessionSnapshot.value
        if (session.user == null || session.generation != generation ||
            session.user?.photoOwner() != owner
        ) throw CancellationException("Photo session changed")
    }

    override suspend fun capture(target: OrderPhotoTarget, write: suspend OrderPhotoOutput.(String) -> Unit): String? {
        val generation = sessions.sessionSnapshot.value.generation
        requireOwner(target.owner, generation)
        recoverInterruptedRequests()
        return fileLock.withLock {
            requireOwner(target.owner, generation)
            recoverFiles(target.order, target.owner)
            require(target.type != ImageType.CUSTOMER)
            val elder = target.type == ImageType.ELDER_VERIFICATION
            val limit = if (elder) null else config.getMaxServicePhotoCount().takeIf { it > 0 }
            val output = imagePipeline.reservedWatermarkFile(target.captureId)
            requireOwner(target.owner, generation)
            val row = orderImageDao.reserve(OrderImageEntityDb(
                orderId = target.order.orderId, imageType = target.type.value, localUri = Uri.fromFile(output).toString(),
                localPath = output.path, captureId = target.captureId, captureOwner = target.owner,
                capturePlanId = target.order.planId, fileState = PhotoFileState.RESERVED, binding = if (elder) ElderPhotoBinding.READY else null,
            ), limit)
            if (row.fileState == PhotoFileState.READY) {
                requireOwner(target.owner, generation)
                return@withLock row.localUri
            }
            val journal = object : OrderPhotoOutput {
                override suspend fun markShutter() {
                    requireOwner(target.owner, generation)
                    check(orderImageDao.markShutter(row.id) == 1)
                }
                override suspend fun cancelUnfiredShutter() {
                    orderImageDao.cancelUnfiredShutter(row.id, row.fileState)
                }
                override suspend fun recordEncoding(size: Long, sha256: String) {
                    requireOwner(target.owner, generation)
                    check(orderImageDao.recordEncoding(row.id, size, sha256) == 1)
                }
            }
            try {
                requireOwner(target.owner, generation)
                journal.write(requireNotNull(row.localPath))
            } finally {
                withContext(NonCancellable) {
                    orderImageDao.ownedPhoto(row.orderId, target.order.planId, target.owner, row.id)?.let { settleFile(it) }
                }
            }
            requireOwner(target.owner, generation)
            orderImageDao.captureById(target.captureId, target.order.orderId, target.order.planId, target.owner)?.takeIf { it.fileState == PhotoFileState.READY }?.localUri
        }
    }

    private suspend fun settleFile(row: OrderImageEntityDb) {
        val owner = requireNotNull(row.captureOwner)
        val plan = requireNotNull(row.capturePlanId)
        if (row.fileState == PhotoFileState.REMOVING) {
            // A failed file removal remains hidden and can be retried on the next read.
            if (imagePipeline.releaseManagedImage(Uri.parse(row.localPath ?: row.localUri))) {
                row.localPath?.let { withContext(io) { imagePipeline.discardStagingFile(File(it)) } }
                orderImageDao.deleteRemoved(row.id, row.orderId, plan, owner)
            }
            return
        }
        val target = File(requireNotNull(row.localPath))
        if (withContext(io) { imagePipeline.recoverWatermarkedFile(target, row.jpegSize, row.jpegSha256) }) {
            orderImageDao.publishFile(row.id, row.orderId, plan, owner)
            withContext(io) { imagePipeline.discardStagingFile(target) }
        } else if (row.fileState == PhotoFileState.RESERVED && !withContext(io) { imagePipeline.hasCaptureEvidence(target) }) {
            withContext(io) { imagePipeline.discardStagingFile(target) }
            orderImageDao.discardReservation(row.id, row.orderId, plan, owner)
        } else {
            orderImageDao.requireRetake(row.id)
        }
    }

    private suspend fun recoverFiles(order: OrderKey, owner: String) {
        orderImageDao.unfinishedFiles(order.orderId, order.planId, owner).forEach { settleFile(it) }
    }

    override suspend fun getImagesByOrderId(orderKey: OrderKey): List<OrderImageEntity> {
        val session = sessions.sessionSnapshot.value
        val owner = session.user?.photoOwner() ?: return emptyList()
        fileLock.withLock { recoverFiles(orderKey, owner) }
        return orderImageDao.careFiles(orderKey.orderId, orderKey.planId, owner).map { it.toModel() }
            .also { requireOwner(owner, session.generation) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observeImagesByOrderId(orderKey: OrderKey): Flow<List<OrderImageEntity>> =
        sessions.sessionSnapshot.map { it.user?.photoOwner() }.distinctUntilChanged().flatMapLatest { owner ->
            if (owner == null) flowOf(emptyList()) else flow {
                fileLock.withLock { recoverFiles(orderKey, owner) }
                emitAll(orderImageDao.observeCareFiles(orderKey.orderId, orderKey.planId, owner)
                    .map { rows -> rows.map { it.toModel() } })
            }
        }

    override suspend fun elderPhoto(order: OrderKey): OrderImageEntity? {
        recoverInterruptedRequests()
        val session = sessions.sessionSnapshot.value
        val owner = session.user?.photoOwner() ?: return null
        fileLock.withLock { recoverFiles(order, owner) }
        return orderImageDao.elderForPlan(order.orderId, order.planId, owner)?.takeIf { it.fileState == PhotoFileState.READY }?.toModel()
            .also { requireOwner(owner, session.generation) }
    }

    override suspend fun upload(photo: OrderImageEntity): String = try {
        uploadLock.withLock { uploadLocked(photo) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        DiagnosticEventTracker.trackError(
            category = DiagnosticCategory.PHOTO_UPLOAD, event = "cloud_upload_failure",
            description = "订单照片上传失败", throwable = error,
            extras = mapOf("orderId" to photo.orderId, "planId" to photo.capturePlanId,
                "imageType" to photo.imageType, "taskIdLength" to photo.id.toString().length),
        )
        throw error
    }

    private suspend fun uploadLocked(photo: OrderImageEntity): String {
        val generation = sessions.sessionSnapshot.value.generation
        requireOwner(photo.captureOwner, generation)
        val owner = requireNotNull(photo.captureOwner)
        val plan = requireNotNull(photo.capturePlanId)
        val row = requireNotNull(orderImageDao.ownedPhoto(photo.orderId, plan, owner, photo.id))
        check(row.fileState == PhotoFileState.READY && row.localUri == photo.localUri && row.captureOwner == photo.captureOwner)
        row.cloudKey?.takeIf { row.uploadStatus == ImageUploadStatus.SUCCESS.value }?.let { return it }
        val folder = CosConstants.DEFAULT_FOLDER_TYPE
        val key = row.objectKey ?: run {
            val newKey = cos.photoObjectKey(folder, "${requireNotNull(row.captureId)}.jpg", generation)
            requireOwner(owner, generation)
            check(orderImageDao.reserveObjectKey(row.id, row.orderId, plan, owner, newKey) == 1)
            newKey
        }
        requireOwner(owner, generation)
        // After a lost PUT receipt or a failed Room update, the same immutable object may already exist.
        val localSize = if (row.objectKey != null) withContext(io) {
            Uri.parse(row.localUri).path?.let { File(it).length() }?.takeIf { it > 0 }
        } else null
        if (localSize == null || cos.getFileSize(key, generation) != localSize) {
            requireOwner(row.captureOwner, generation)
            val result = cos.uploadFile(UploadParams(row.localUri, key, folder, "image/jpeg", photoSessionGeneration = generation))
            if (!result.success || result.key != key) throw IOException(result.errorMessage ?: "Photo upload failed")
        }
        requireOwner(row.captureOwner, generation)
        check(orderImageDao.updateUploadSuccess(row.orderId, plan, owner, row.id, ImageUploadStatus.SUCCESS.value, key) == 1) {
            "Order photo upload result has no matching local record"
        }
        return key
    }

    override suspend fun queueBinding(photo: OrderImageEntity, key: String, generation: Long, retryRejected: Boolean): Boolean {
        recoverInterruptedRequests()
        val owner = requireNotNull(photo.captureOwner)
        requireOwner(owner, generation)
        return orderImageDao.queueBinding(photo.id, photo.orderId, requireNotNull(photo.capturePlanId), owner,
            key, retryRejected)
    }

    override suspend fun startBinding(photo: OrderImageEntity, generation: Long) {
        val owner = requireNotNull(photo.captureOwner)
        requireOwner(owner, generation)
        check(orderImageDao.startBinding(photo.id, photo.orderId, requireNotNull(photo.capturePlanId), owner) == 1)
    }

    override suspend fun finishBinding(photo: OrderImageEntity, result: ElderPhotoBinding) {
        val owner = requireNotNull(photo.captureOwner)
        val plan = requireNotNull(photo.capturePlanId)
        orderImageDao.settleBinding(photo.id, photo.orderId, plan, owner, result)
        if (result == ElderPhotoBinding.BOUND) settleConfirmedFiles(OrderKey(photo.orderId, plan), owner)
    }

    override suspend fun deleteImage(order: OrderKey, imageId: Long) {
        val account = currentAccount() ?: throw CancellationException("Photo session ended")
        recoverInterruptedRequests()
        fileLock.withLock {
            requireOwner(account.owner, account.generation)
            val row = orderImageDao.ownedPhoto(order.orderId, order.planId, account.owner, imageId) ?: return
            check(orderImageDao.removeCarePhoto(order.orderId, order.planId, account.owner, imageId) == 1)
            settleFile(row.copy(fileState = PhotoFileState.REMOVING))
        }
    }

    override suspend fun recordedPhotoOrder(orderId: Long): OrderKey? {
        val account = currentAccount() ?: return null
        val plan = orderImageDao.recordedPlans(orderId, account.owner).singleOrNull()
        requireOwner(account.owner, account.generation)
        return plan?.takeIf { it > 0 }?.let { OrderKey(orderId, it) }
    }

    override suspend fun checkoutAccountIfReady(order: OrderKey): PhotoAccount? {
        val account = currentAccount() ?: return null
        val existing = existing(order, account)
        val ready = existing != null || orderImageDao.readyMembers(order, account) != null
        requireOwner(account.owner, account.generation)
        return account.takeIf { ready }
    }

    override suspend fun existing(order: OrderKey, account: PhotoAccount): CheckoutPreparation? {
        recoverInterruptedRequests()
        requireOwner(account.owner, account.generation)
        recoverCheckoutReceipt(order, account)
        val status = orderImageDao.checkoutStatus(order, account.owner)
        if (status is CheckoutPreparation.Confirmed) {
            orderImageDao.markAcknowledgedElderForRemoval(order.orderId, order.planId, account.owner)
            settleConfirmedFiles(order, account.owner)
        }
        return status
    }

    override suspend fun prepare(order: OrderKey, account: PhotoAccount): CheckoutPreparation {
        recoverInterruptedRequests()
        requireOwner(account.owner, account.generation)
        recoverCheckoutReceipt(order, account)
        return fileLock.withLock {
            recoverFiles(order, account.owner)
            requireOwner(account.owner, account.generation)
            orderImageDao.prepareCheckout(order, account).also { result ->
                if (result is CheckoutPreparation.Ready) liveCheckouts.update { it + result.checkout.id }
            }
        }
    }

    override suspend fun awaitReceipt(order: OrderKey, account: PhotoAccount, attemptId: String): CheckoutPreparation? {
        // prepare() registers the owner before dropping fileLock. This also covers the interval after the SQL commit.
        fileLock.withLock { requireOwner(account.owner, account.generation) }
        liveCheckouts.combine(sessions.sessionSnapshot) { live, session ->
            if (session.photoAccount() != account) throw CancellationException("Checkout session changed")
            attemptId !in live
        }.first { it }
        recoverCheckoutReceipt(order, account)
        orderImageDao.releasePreparation(attemptId)
        orderImageDao.markUnknown(attemptId)
        return existing(order, account)
    }

    override suspend fun releasePreparation(checkout: PhotoCheckout) {
        try {
            if (orderImageDao.releasePreparation(checkout.id) != 0) liveCheckouts.update { it - checkout.id }
        } catch (failure: Exception) {
            liveCheckouts.update { it - checkout.id }
            throw failure
        }
    }

    override suspend fun startSending(checkout: PhotoCheckout) {
        requireOwner(checkout.account.owner, checkout.account.generation)
        orderImageDao.startCheckout(checkout)
    }

    override suspend fun settle(checkout: PhotoCheckout, receipt: CheckoutReceipt) {
        val key = checkout.account.owner to checkout.order
        receiptWrites.withLock {
            try {
                when (receipt) {
                    CheckoutReceipt.UnsentOrRejected -> orderImageDao.releaseCheckout(checkout.id)
                    CheckoutReceipt.Unknown -> orderImageDao.markUnknown(checkout.id)
                    is CheckoutReceipt.Confirmed -> orderImageDao.acknowledge(checkout, receipt.minutes)
                }
                localReceipts.remove(key, UnwrittenReceipt(checkout, receipt))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                localReceipts[key] = UnwrittenReceipt(checkout, receipt)
                if (receipt != CheckoutReceipt.UnsentOrRejected) throw UnconfirmedCheckout(failure)
                throw failure
            } finally {
                liveCheckouts.update { it - checkout.id }
            }
        }
        if (receipt is CheckoutReceipt.Confirmed) settleConfirmedFiles(checkout.order, checkout.account.owner)
    }

    private suspend fun recoverCheckoutReceipt(order: OrderKey, account: PhotoAccount) {
        localReceipts[account.owner to order]?.let { (checkout, receipt) -> settle(checkout, receipt) }
    }

    private suspend fun settleConfirmedFiles(order: OrderKey, owner: String) {
        try {
            fileLock.withLock {
                orderImageDao.removedFiles(order.orderId, order.planId, owner).forEach { settleFile(it) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logE("Confirmed order photo cleanup will resume on the next read", throwable = error)
        }
    }

}
