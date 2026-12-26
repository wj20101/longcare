package com.ytone.longcare.domain.repository

import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.model.CheckoutPreparation
import com.ytone.longcare.model.CheckoutReceipt
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.PhotoAccount
import com.ytone.longcare.model.PhotoCheckout

interface OrderPhotoCheckout {
    fun currentAccount(): PhotoAccount?
    suspend fun existing(order: OrderKey, account: PhotoAccount): CheckoutPreparation?
    suspend fun awaitReceipt(order: OrderKey, account: PhotoAccount, attemptId: String): CheckoutPreparation?
    suspend fun prepare(order: OrderKey, account: PhotoAccount): CheckoutPreparation
    suspend fun releasePreparation(checkout: PhotoCheckout)
    suspend fun startSending(checkout: PhotoCheckout)
    suspend fun settle(checkout: PhotoCheckout, receipt: CheckoutReceipt)
}

class UnconfirmedCheckout(cause: Throwable? = null) : Exception("Checkout receipt unknown", cause)
class CheckoutLocationRejected(val failure: LocationFailure) :
    Exception("Location no longer usable at checkout")
