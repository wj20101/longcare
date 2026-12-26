package com.ytone.longcare.features.servicecountdown.vm

import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.model.*
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServiceCountdownImageDelegateTest {
    private val repository = mockk<OrderImageRepository>()
    private val key = OrderKey(7)
    private val account = PhotoAccount("1:2:3", 1)
    private val delegate = ServiceCountdownImageDelegate(repository)

    @Test fun incompleteCheckoutCannotUseAnEarlierReadyAccount() = runTest {
        coEvery { repository.checkoutAccountIfReady(key) } returnsMany listOf(account, null)
        assertEquals(account, delegate.checkoutAccountIfReady(key))
        assertNull(delegate.checkoutAccountIfReady(key))
        coVerify(exactly = 2) { repository.checkoutAccountIfReady(key) }
    }

    @Test fun readFailureDoesNotReusePhotosOrReportMissingUploads() = runTest {
        coEvery { repository.checkoutAccountIfReady(key) } throws java.io.IOException("Room unavailable")
        assertTrue(runCatching { delegate.checkoutAccountIfReady(key) }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun lateReadCannotApproveAnotherOrder() = runTest { staleRead(OrderKey(8)) }
    @Test fun lateReadCannotOverrideNewerResultForSameOrder() = runTest { staleRead(key) }

    private suspend fun TestScope.staleRead(next: OrderKey) {
        val gate = CompletableDeferred<PhotoAccount?>()
        var reads = 0
        coEvery { repository.checkoutAccountIfReady(any()) } coAnswers {
            if (++reads == 1) gate.await() else null
        }
        val old = async { delegate.checkoutAccountIfReady(key) }
        runCurrent()
        assertNull(delegate.checkoutAccountIfReady(next))
        gate.complete(account)
        old.join()
        assertTrue(old.isCancelled)
    }
}
