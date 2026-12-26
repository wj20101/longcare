package com.ytone.longcare.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.ytone.longcare.model.ElderPhotoBinding
import com.ytone.longcare.model.ImageType
import com.ytone.longcare.domain.repository.PhotoPlanUnconfirmed
import com.ytone.longcare.domain.repository.PhotoLimitReached
import com.ytone.longcare.data.database.entity.PhotoFileState
import com.ytone.longcare.data.database.entity.OrderImageEntityDb
import kotlinx.coroutines.flow.Flow

private const val CARE_FILES = PHOTO_SCOPE + " AND image_type IN (0,1,2,3) AND file_state IN ('READY','RETAKE')"

/**
 * 订单图片DAO
 */
@Dao
interface OrderImageDao : PhotoCheckoutDao {
    
    @Query("SELECT * FROM order_images WHERE " + CARE_FILES + " ORDER BY id")
    suspend fun careFiles(orderId: Long, planId: Int, owner: String): List<OrderImageEntityDb>

    @Query("SELECT * FROM order_images WHERE " + CARE_FILES + " ORDER BY id")
    fun observeCareFiles(orderId: Long, planId: Int, owner: String): Flow<List<OrderImageEntityDb>>

    @Query("SELECT * FROM order_images WHERE " + PHOTO_SCOPE + " AND capture_id=:id")
    suspend fun captureById(id: String, orderId: Long, planId: Int, owner: String): OrderImageEntityDb?

    @Query("SELECT * FROM order_images WHERE " + PHOTO_SCOPE + " AND file_state<>'READY'")
    suspend fun unfinishedFiles(orderId: Long, planId: Int, owner: String): List<OrderImageEntityDb>

    @Query("SELECT * FROM order_images WHERE capture_owner=:owner AND capture_plan_id>0 " +
        "AND capture_id IS NOT NULL AND file_state='REMOVING' ORDER BY id")
    suspend fun pendingRemovals(owner: String): List<OrderImageEntityDb>

    @Query("SELECT * FROM order_images WHERE " + PHOTO_SCOPE + " AND file_state='REMOVING'")
    suspend fun removedFiles(orderId: Long, planId: Int, owner: String): List<OrderImageEntityDb>

    @Query("SELECT * FROM order_images WHERE order_id=:orderId AND capture_plan_id=:planId AND capture_owner=:owner AND image_type=4 AND file_state<>'REMOVING' ORDER BY id DESC LIMIT 1")
    suspend fun elderFile(orderId: Long, planId: Int, owner: String): OrderImageEntityDb?

    @Transaction
    suspend fun elderForPlan(orderId: Long, planId: Int, owner: String): OrderImageEntityDb? {
        if (conflictingPlan(orderId, planId, owner)) throw PhotoPlanUnconfirmed()
        return elderFile(orderId, planId, owner)
    }

    @Query("SELECT * FROM order_images WHERE " + PHOTO_SCOPE +
        " AND image_type=:type AND file_state='RETAKE' ORDER BY id LIMIT 1")
    suspend fun retakeSlot(orderId: Long, planId: Int, owner: String, type: Int): OrderImageEntityDb?

    @Query("UPDATE order_images SET capture_id=:captureId WHERE id=:id AND file_state='RETAKE'")
    suspend fun reuseSlot(id: Long, captureId: String)

    @Query("SELECT COUNT(*) FROM order_images WHERE " + PHOTO_SCOPE + " AND file_state<>'REMOVING' AND (image_type=:type OR (:type=1 AND image_type=0))")
    suspend fun countReserved(orderId: Long, planId: Int, owner: String, type: Int): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCapture(photo: OrderImageEntityDb): Long

    @Transaction
    suspend fun reserve(photo: OrderImageEntityDb, limit: Int?): OrderImageEntityDb {
        val owner = requireNotNull(photo.captureOwner)
        val plan = requireNotNull(photo.capturePlanId)
        if (conflictingPlan(photo.orderId, plan, owner)) throw PhotoPlanUnconfirmed()
        captureById(requireNotNull(photo.captureId), photo.orderId, plan, owner)?.let { prior ->
            check(prior.fileState != PhotoFileState.REMOVING) { "Photo was removed" }
            check(prior.imageType == photo.imageType)
            if (prior.fileState != PhotoFileState.READY) check(checkoutRecord(photo.orderId, plan, owner) == null)
            return prior
        }
        check(checkoutRecord(photo.orderId, plan, owner) == null) { "Order checkout is in progress" }
        retakeSlot(photo.orderId, plan, owner, photo.imageType)?.let { slot ->
            reuseSlot(slot.id, photo.captureId)
            return slot.copy(captureId = photo.captureId)
        }
        if (photo.imageType == ImageType.ELDER_VERIFICATION.value) {
            elderFile(photo.orderId, plan, owner)?.let { return it }
        } else if (limit != null && countReserved(photo.orderId, plan, owner, photo.imageType) >= limit) {
            throw PhotoLimitReached(limit)
        }
        return photo.copy(id = insertCapture(photo))
    }

    @Query("UPDATE order_images SET file_state='CAPTURING' WHERE id=:id AND file_state IN ('RESERVED','RETAKE')")
    suspend fun markShutter(id: Long): Int

    @Query("UPDATE order_images SET file_state=:previous WHERE id=:id AND file_state='CAPTURING'")
    suspend fun cancelUnfiredShutter(id: Long, previous: PhotoFileState)

    @Query("UPDATE order_images SET jpeg_size=:size,jpeg_sha256=:sha256 WHERE id=:id AND file_state='CAPTURING'")
    suspend fun recordEncoding(id: Long, size: Long, sha256: String): Int

    @Query("UPDATE order_images SET file_state='RETAKE' WHERE id=:id AND file_state IN ('RESERVED','CAPTURING')")
    suspend fun requireRetake(id: Long)

    @Query("UPDATE order_images SET file_state='READY' WHERE " + PHOTO_SCOPE + " AND id=:id AND file_state IN ('RESERVED','CAPTURING','RETAKE')")
    suspend fun publishFile(id: Long, orderId: Long, planId: Int, owner: String): Int

    @Query("DELETE FROM order_images WHERE " + PHOTO_SCOPE + " AND id=:id AND file_state='RESERVED'")
    suspend fun discardReservation(id: Long, orderId: Long, planId: Int, owner: String)

    @Query("UPDATE order_images SET object_key=:key WHERE " + PHOTO_SCOPE + " AND id=:id AND file_state='READY' AND object_key IS NULL")
    suspend fun reserveObjectKey(id: Long, orderId: Long, planId: Int, owner: String, key: String): Int

    @Query("UPDATE order_images SET binding='UNKNOWN' WHERE binding='SENDING'")
    suspend fun recoverInterruptedBindings()

    @Query("UPDATE order_images SET binding='REJECTED' WHERE binding='QUEUED'")
    suspend fun releaseQueuedBindings()

    @Query("UPDATE order_images SET binding='QUEUED' WHERE " + PHOTO_SCOPE +
        " AND id=:id AND file_state='READY' AND cloud_key=:key " +
        "AND (binding='READY' OR (:retryRejected AND binding='REJECTED'))")
    suspend fun queueElder(id: Long, orderId: Long, planId: Int, owner: String, key: String, retryRejected: Boolean): Int

    @Transaction
    suspend fun queueBinding(id: Long, orderId: Long, planId: Int, owner: String, key: String, retryRejected: Boolean): Boolean {
        if (elderForPlan(orderId, planId, owner)?.id != id) return false
        return queueElder(id, orderId, planId, owner, key, retryRejected) == 1
    }

    @Query("UPDATE order_images SET binding='SENDING' WHERE " + PHOTO_SCOPE + " AND id=:id AND binding='QUEUED'")
    suspend fun startBinding(id: Long, orderId: Long, planId: Int, owner: String): Int

    @Query("UPDATE order_images SET binding=:result WHERE " + PHOTO_SCOPE +
        " AND id=:id AND binding IN ('QUEUED','SENDING')")
    suspend fun finishBinding(id: Long, orderId: Long, planId: Int, owner: String, result: ElderPhotoBinding): Int

    @Transaction
    suspend fun settleBinding(id: Long, orderId: Long, planId: Int, owner: String, result: ElderPhotoBinding) {
        val row = ownedPhoto(orderId, planId, owner, id) ?: return
        if (row.binding != result) check(finishBinding(id, orderId, planId, owner, result) == 1)
        markAcknowledgedElderForRemoval(orderId, planId, owner)
    }

    @Transaction
    suspend fun recoverInterruptedRequests() {
        releaseQueuedBindings()
        recoverInterruptedBindings()
        releaseAbandonedPreparations()
        retainUnacknowledgedCheckouts()
    }

    @Query("SELECT * FROM order_images WHERE " + PHOTO_SCOPE + " AND id=:id")
    suspend fun ownedPhoto(orderId: Long, planId: Int, owner: String, id: Long): OrderImageEntityDb?

    @Query("UPDATE order_images SET file_state='REMOVING' WHERE " + PHOTO_SCOPE +
        " AND id=:id AND file_state='READY' AND binding IS NULL AND NOT EXISTS " +
        "(SELECT 1 FROM photo_checkouts WHERE owner=:owner AND orderId=:orderId AND planId=:planId)")
    suspend fun removeCarePhoto(orderId: Long, planId: Int, owner: String, id: Long): Int

    @Query("UPDATE order_images SET upload_status = :status, cloud_key = :cloudKey, cloud_url = NULL, updated_at = :updatedAt WHERE " + PHOTO_SCOPE + " AND id=:id AND file_state='READY' AND (cloud_key IS NULL OR cloud_key=:cloudKey)")
    suspend fun updateUploadSuccess(orderId: Long, planId: Int, owner: String, id: Long, status: Int, cloudKey: String, updatedAt: Long = System.currentTimeMillis()): Int

    @Query("DELETE FROM order_images WHERE " + PHOTO_SCOPE + " AND id=:id AND file_state='REMOVING'")
    suspend fun deleteRemoved(id: Long, orderId: Long, planId: Int, owner: String)
}
