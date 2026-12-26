package com.ytone.longcare.features.endservice.vm

import kotlinx.coroutines.flow.MutableStateFlow
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.model.*
import io.mockk.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EndServiceCheckoutPreparationTest {
    private val images = mockk<OrderImageRepository>()
    private val key = OrderKey(7, 3)
    private val login = MutableStateFlow(UserSessionSnapshot(1, User(userId = 7, companyId = 2, accountId = 3)))
    private val account = requireNotNull(login.value.photoAccount())
    private val sessions = mockk<UserSessionRepository> { every { sessionSnapshot } returns login }
    private lateinit var vm: EndServiceSelectionViewModel

    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        val details = mockk<OrderDetailRepository> {
            every { getCachedOrderInfo(any()) } returns ServiceOrderInfoModel(projectList = listOf(
                ServiceProjectM(projectId = 1), ServiceProjectM(projectId = 2)))
        }
        vm = EndServiceSelectionViewModel(details, mockk<ResourceTextResolver> { every { text(any()) } returns "photos error" }, images, sessions)
        coEvery { images.checkoutAccountIfReady(any()) } returns account
    }
    @After fun cleanup() { Dispatchers.resetMain(); unmockkAll() }

    @Test fun `one Room read freezes projects end type and validated photos while duplicate clicks are ignored`() = runTest {
        vm.initData(key, listOf(1, 2), account.owner); runCurrent()
        val response = CompletableDeferred<PhotoAccount?>()
        coEvery { images.checkoutAccountIfReady(key) } coAnswers { response.await() }
        val preparation = async { vm.prepareCheckout(key, 2, account.owner) }
        runCurrent()
        assertTrue(vm.isPreparingCheckout.value)
        vm.toggleSelection(1)
        vm.deselectAll()
        assertEquals(setOf(1, 2), vm.selectedProjectIds.value)
        assertNull(vm.prepareCheckout(key, 1, account.owner))
        response.complete(account)
        val info = (preparation.await() as CheckoutPreparation.Ready).info
        assertEquals(listOf(1, 2), info.projectIdList)
        assertEquals(account.owner, info.photoOwner)
        assertEquals(2, info.endType)
        assertFalse(vm.isPreparingCheckout.value)
        coVerify(exactly = 1) { images.checkoutAccountIfReady(key) }
    }

    @Test fun `missing uploads and database failures reject navigation and release the button`() = runTest {
        vm.initData(key, listOf(1), account.owner); runCurrent()
        coEvery { images.checkoutAccountIfReady(key) } returns null
        assertTrue(vm.prepareCheckout(key, 1, account.owner) is CheckoutPreparation.Rejected)
        coEvery { images.checkoutAccountIfReady(key) } throws IOException("unavailable")
        assertTrue(vm.prepareCheckout(key, 1, account.owner) is CheckoutPreparation.Rejected)
        assertFalse(vm.isPreparingCheckout.value)
    }

    @Test fun `changing orders discards an old preparation and never navigates with its photos`() = runTest {
        vm.initData(key, listOf(1), account.owner); runCurrent()
        val response = CompletableDeferred<PhotoAccount?>()
        coEvery { images.checkoutAccountIfReady(key) } coAnswers { response.await() }
        val old = async { vm.prepareCheckout(key, 1, account.owner) }
        runCurrent()
        val next = OrderKey(8)
        vm.initData(next, listOf(2), account.owner); runCurrent()
        response.complete(account)
        assertNull(old.await())
        val info = (vm.prepareCheckout(next, 1, account.owner) as CheckoutPreparation.Ready).info
        assertEquals(listOf(2), info.projectIdList)
    }

    @Test fun `leaving during preparation propagates cancellation and releases the button`() = runTest {
        vm.initData(key, listOf(1), account.owner); runCurrent()
        coEvery { images.checkoutAccountIfReady(key) } coAnswers { awaitCancellation() }
        val pending = async { vm.prepareCheckout(key, 1, account.owner) }
        runCurrent()
        pending.cancelAndJoin()
        assertTrue(pending.isCancelled)
        assertFalse(vm.isPreparingCheckout.value)
    }
}
