package com.ytone.longcare.features.servicecountdown.vm

import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.PhotoAccount
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Read the current Room gate on every tap. Never navigate based on an older button press. */
internal class ServiceCountdownImageDelegate(private val repository: OrderImageRepository) {
    private val readId = AtomicLong()

    suspend fun checkoutAccountIfReady(order: OrderKey): PhotoAccount? {
        val id = readId.incrementAndGet()
        val account = repository.checkoutAccountIfReady(order)
        currentCoroutineContext().ensureActive()
        if (readId.get() != id) throw CancellationException("Checkout check superseded")
        return account
    }
}
