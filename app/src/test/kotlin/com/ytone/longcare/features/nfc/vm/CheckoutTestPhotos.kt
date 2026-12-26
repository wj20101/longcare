package com.ytone.longcare.features.nfc.vm

import com.ytone.longcare.domain.repository.OrderPhotoCheckout
import com.ytone.longcare.model.*
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

internal val checkoutActor = PhotoAccount("2:3:7", 1L)
internal fun testCheckout(order: OrderKey) = PhotoCheckout(
    "test-attempt", order, checkoutActor,
    listOf(CheckoutPhoto(1, 1, "before"), CheckoutPhoto(2, 2, "middle"), CheckoutPhoto(3, 3, "after")),
)
internal fun readyCheckouts(): OrderPhotoCheckout = mockk(relaxed = true) {
    every { currentAccount() } returns checkoutActor
    coEvery { existing(any(), any()) } returns null
    coEvery { prepare(any(), checkoutActor) } coAnswers { CheckoutPreparation.Ready(testCheckout(firstArg())) }
}
