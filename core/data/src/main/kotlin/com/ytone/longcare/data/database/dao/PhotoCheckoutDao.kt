package com.ytone.longcare.data.database.dao

import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import com.ytone.longcare.data.database.entity.CheckoutPhase
import com.ytone.longcare.data.database.entity.OrderImageEntityDb
import com.ytone.longcare.data.database.entity.PhotoCheckoutEntity
import com.ytone.longcare.data.database.entity.PhotoFileState
import com.ytone.longcare.model.*
import java.util.UUID

internal const val PHOTO_SCOPE = "order_id=:orderId AND capture_plan_id=:planId AND capture_owner=:owner"

interface PhotoCheckoutDao {
    @Query("SELECT * FROM photo_checkouts WHERE orderId=:orderId AND planId=:planId AND owner=:owner")
    suspend fun checkoutRecord(orderId: Long, planId: Int, owner: String): PhotoCheckoutEntity?

    @Query("SELECT capture_plan_id FROM order_images WHERE order_id=:orderId AND capture_owner=:owner " +
        "AND capture_plan_id IS NOT NULL AND file_state<>'REMOVING' UNION " +
        "SELECT planId FROM photo_checkouts WHERE orderId=:orderId AND owner=:owner")
    suspend fun recordedPlans(orderId: Long, owner: String): List<Int>

    suspend fun conflictingPlan(orderId: Long, planId: Int, owner: String): Boolean =
        planId <= 0 || recordedPlans(orderId, owner).any { it != planId }

    @Transaction
    suspend fun checkoutStatus(order: OrderKey, owner: String): CheckoutPreparation? {
        if (conflictingPlan(order.orderId, order.planId, owner)) {
            return CheckoutPreparation.PlanConflict
        }
        return checkoutRecord(order.orderId, order.planId, owner)?.status()
    }

    @Query("SELECT * FROM order_images WHERE " + PHOTO_SCOPE + " AND image_type IN (1,2,3) AND file_state<>'REMOVING' ORDER BY id")
    suspend fun checkoutRows(orderId: Long, planId: Int, owner: String): List<OrderImageEntityDb>

    @Insert
    suspend fun insertCheckout(record: PhotoCheckoutEntity)

    @Query("UPDATE photo_checkouts SET phase='SENDING' WHERE id=:id AND phase='PREPARED'")
    suspend fun beginSending(id: String): Int

    @Query("DELETE FROM photo_checkouts WHERE id=:id AND phase='PREPARED'")
    suspend fun releasePreparation(id: String): Int

    @Query("DELETE FROM photo_checkouts WHERE id=:id AND phase IN ('PREPARED','SENDING')")
    suspend fun releaseCheckout(id: String)

    @Query("UPDATE photo_checkouts SET phase='UNKNOWN' WHERE id=:id AND phase='SENDING'")
    suspend fun markUnknown(id: String)

    @Query("UPDATE photo_checkouts SET phase='CONFIRMED', minutes=:minutes WHERE id=:id AND phase='SENDING'")
    suspend fun confirmCheckout(id: String, minutes: Int): Int

    @Query("UPDATE order_images SET file_state='REMOVING' WHERE " + PHOTO_SCOPE +
        " AND id=:id AND image_type=:type AND cloud_key=:key AND upload_status=2 AND file_state='READY'")
    suspend fun removeConfirmedMember(orderId: Long, planId: Int, owner: String, id: Long, type: Int, key: String): Int

    // Elder JPEGs are acknowledged by their own binding API, never by inclusion in EndOrder.
    @Query("UPDATE order_images SET file_state='REMOVING' WHERE " + PHOTO_SCOPE +
        " AND image_type=4 AND binding='BOUND' AND cloud_key IS NOT NULL AND file_state='READY' AND EXISTS " +
        "(SELECT 1 FROM photo_checkouts WHERE owner=:owner AND orderId=:orderId AND planId=:planId AND phase='CONFIRMED')")
    suspend fun markAcknowledgedElderForRemoval(orderId: Long, planId: Int, owner: String)

    @Query("DELETE FROM photo_checkouts WHERE phase='PREPARED'")
    suspend fun releaseAbandonedPreparations()

    @Query("UPDATE photo_checkouts SET phase='UNKNOWN' WHERE phase='SENDING'")
    suspend fun retainUnacknowledgedCheckouts()

    @Transaction
    suspend fun prepareCheckout(order: OrderKey, account: PhotoAccount): CheckoutPreparation {
        checkoutStatus(order, account.owner)?.let { return it }
        val photos = readyMembers(order, account) ?: return CheckoutPreparation.PhotosRequired
        val id = UUID.randomUUID().toString()
        insertCheckout(PhotoCheckoutEntity(id, account.owner, order.orderId, order.planId, photos))
        return CheckoutPreparation.Ready(PhotoCheckout(id, order, account, photos))
    }

    suspend fun readyMembers(order: OrderKey, account: PhotoAccount): List<CheckoutPhoto>? {
        val rows = checkoutRows(order.orderId, order.planId, account.owner)
        if (rows.none { it.imageType == ImageType.BEFORE_CARE.value } ||
            rows.none { it.imageType == ImageType.AFTER_CARE.value }) return null
        return rows.map { row ->
            if (row.fileState != PhotoFileState.READY || row.uploadStatus != ImageUploadStatus.SUCCESS.value ||
                row.cloudKey.isNullOrBlank()) return null
            CheckoutPhoto(row.id, row.imageType, row.cloudKey)
        }
    }

    @Transaction
    suspend fun startCheckout(checkout: PhotoCheckout) {
        val record = requireNotNull(checkoutRecord(checkout.order.orderId, checkout.order.planId, checkout.account.owner))
        check(record.id == checkout.id && record.photos == checkout.photos)
        check(readyMembers(checkout.order, checkout.account) == record.photos) { "Checkout photos changed" }
        check(beginSending(record.id) == 1) { "Checkout already dispatched" }
    }

    @Transaction
    suspend fun acknowledge(checkout: PhotoCheckout, minutes: Int) {
        val order = checkout.order
        val owner = checkout.account.owner
        val record = requireNotNull(checkoutRecord(order.orderId, order.planId, owner))
        check(record.id == checkout.id && record.photos == checkout.photos)
        if (record.phase == CheckoutPhase.CONFIRMED) return
        check(confirmCheckout(record.id, minutes) == 1)
        for (photo in record.photos) {
            check(removeConfirmedMember(order.orderId, order.planId, owner, photo.id, photo.type, photo.key) == 1)
        }
        markAcknowledgedElderForRemoval(order.orderId, order.planId, owner)
    }
}

internal fun PhotoCheckoutEntity.status(): CheckoutPreparation = when (phase) {
    CheckoutPhase.CONFIRMED -> CheckoutPreparation.Confirmed(requireNotNull(minutes))
    CheckoutPhase.UNKNOWN -> CheckoutPreparation.Unknown
    CheckoutPhase.PREPARED, CheckoutPhase.SENDING -> CheckoutPreparation.Pending(id)
}
