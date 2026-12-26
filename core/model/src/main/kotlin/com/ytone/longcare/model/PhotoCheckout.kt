package com.ytone.longcare.model

import com.squareup.moshi.JsonClass

data class PhotoAccount(val owner: String, val generation: Long)

fun UserSessionSnapshot.photoAccount(): PhotoAccount? = user?.let { PhotoAccount(it.photoOwner(), generation) }

/** The route restores its owner across processes; a live entry also pins its original login generation. */
class PhotoEntryAccount(private var entry: PhotoAccount?) {
    @Synchronized
    fun current(owner: String?, active: PhotoAccount?): PhotoAccount? {
        if (active == null || active.owner != owner) return null
        if (entry == null) entry = active
        return active.takeIf { it == entry }
    }
}

@JsonClass(generateAdapter = true)
data class CheckoutPhoto(val id: Long, val type: Int, val key: String)

data class PhotoCheckout(
    val id: String,
    val order: OrderKey,
    val account: PhotoAccount,
    val photos: List<CheckoutPhoto>,
) {
    fun keys(type: ImageType) = photos.filter { it.type == type.value }.map { it.key }
}

sealed interface CheckoutPreparation {
    data class Ready(val checkout: PhotoCheckout) : CheckoutPreparation
    data class Confirmed(val minutes: Int) : CheckoutPreparation
    data object PhotosRequired : CheckoutPreparation
    data class Pending(val attemptId: String) : CheckoutPreparation
    data object Unknown : CheckoutPreparation
    data object PlanConflict : CheckoutPreparation
}

sealed interface CheckoutReceipt {
    data class Confirmed(val minutes: Int) : CheckoutReceipt
    data object UnsentOrRejected : CheckoutReceipt
    data object Unknown : CheckoutReceipt
}
