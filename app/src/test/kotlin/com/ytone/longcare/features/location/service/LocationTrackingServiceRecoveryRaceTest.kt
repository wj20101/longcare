package com.ytone.longcare.features.location.service

import android.app.Application
import android.content.Intent
import com.ytone.longcare.common.utils.KLogger
import com.ytone.longcare.domain.location.LocationAcquisition
import com.ytone.longcare.domain.location.LocationRecoveryRecord
import com.ytone.longcare.domain.location.LocationRecoveryStore
import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.location.locationAccount
import com.ytone.longcare.features.location.core.LocationForegroundServiceController
import com.ytone.longcare.features.location.core.LocationKeepAliveManager
import com.ytone.longcare.features.location.reporting.LocationReportingManager
import com.ytone.longcare.features.location.reporting.LocationReportingStatus
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.model.UserAccountSession
import com.ytone.longcare.model.UserSessionSnapshot
import com.ytone.longcare.model.result.ApiResult
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class LocationTrackingServiceRecoveryRaceTest {
    private val controller = mockk<LocationForegroundServiceController>(relaxed = true)
    private val keepAlive = LocationKeepAliveManager(controller)
    private val orders = mockk<OrderRepository>()
    private val store = mockk<LocationRecoveryStore>(relaxed = true)
    private val login = UserAccountSession(1, 2, 3, 0L)
    private val snapshots = MutableStateFlow(UserSessionSnapshot(1L, null, login))
    private var owner = ""
    private var generation = 0L

    @Before fun setup() {
        KLogger.updateConfig { enabled = false }
        Dispatchers.setMain(StandardTestDispatcher())
        every { controller.start(any(), any(), any()) } answers {
            owner = firstArg()
            generation = secondArg()
        }
        coEvery { store.read() } returns null
        coEvery { orders.getOrderState(any()) } coAnswers { awaitCancellation() }
    }

    @After fun teardown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    @Test fun `late empty bootstrap cannot stop a new visible session`() = assertLateBootstrap(false)

    @Test fun `late failed bootstrap cannot stop a new visible session`() = assertLateBootstrap(true)

    @Test fun `empty sticky start can finish while login storage is unresolved`() = runTest {
        snapshots.value = UserSessionSnapshot.Unresolved
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        val service = service(manager)
        try {
            service.onStartCommand(null, 0, 1)
            runCurrent()
            assertTrue(shadowOf(service).isStoppedBySelf)
            coVerify(exactly = 0) { store.clear(any()) }
            coVerify(exactly = 0) { orders.getOrderState(any()) }
        } finally {
            service.onDestroy()
        }
    }

    @Test fun `sticky start rechecks a nonempty record once cold login resolves`() = runTest {
        snapshots.value = UserSessionSnapshot.Unresolved
        val record = LocationRecoveryRecord(login.locationAccount(), 10, "cold-owner")
        coEvery { store.read() } returns record
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        val service = service(manager)
        every { service.runtimeReadiness.hasLocationPermission() } returns true
        try {
            service.onStartCommand(null, 0, 1)
            runCurrent()
            coVerify(exactly = 0) { orders.getOrderState(any()) }
            coVerify(exactly = 0) { store.clear(any()) }
            assertFalse(shadowOf(service).isStoppedBySelf)
            snapshots.value = UserSessionSnapshot(1L, null, login)
            runCurrent()
            coVerify(exactly = 1) { orders.getOrderState(10) }
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        } finally {
            manager.stopReporting()
            service.onDestroy()
        }
    }

    @Test fun `same account relogin during sticky storage read cannot adopt the earlier order`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        val result = CompletableDeferred<LocationRecoveryRecord?>()
        coEvery { store.read() } coAnswers { result.await() }
        val service = service(manager)
        every { service.runtimeReadiness.hasLocationPermission() } returns true
        try {
            service.onStartCommand(null, 0, 1)
            runCurrent()
            coVerify(exactly = 1) { store.read() }
            snapshots.value = UserSessionSnapshot(2L, null, UserAccountSession(1, 2, 3, 1_000L))
            result.complete(LocationRecoveryRecord(login.locationAccount(), 10, "old-owner"))
            runCurrent()
            coVerify(exactly = 0) { orders.getOrderState(any()) }
            coVerify(exactly = 0) { store.clear(any()) }
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            service.onDestroy()
        }
    }

    @Test fun `failed native startup exposes interruption and allows visible retry before destruction`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        manager.setAccount(login)
        runCurrent()
        val service = service(manager)
        // Consent can change after startForegroundService was accepted but before Service startup.
        every { service.privacyConsentManager.isPrivacyConsented } returns false
        try {
            manager.prepareOrderStart(10)
            service.onStartCommand(startIntent(10), 0, 1)

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(LocationReportingStatus.INTERRUPTED, manager.status.value)
            verify(exactly = 0) {
                service.continuousAmapLocationManager.startContinuousLocation(any(), any())
            }

            // stopSelf is asynchronous; retry must not be blocked by the old accepted dispatch.
            manager.onAppVisible()
            verify(exactly = 2) { controller.start(any(), any(), 10) }
            assertEquals(LocationReportingStatus.PREPARING, manager.status.value)
        } finally {
            manager.stopReporting()
            service.onDestroy()
            runCurrent()
        }
    }

    @Test fun `silently ignored foreground promotion blocks SDK and releases acceptance for visible retry`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        manager.setAccount(login)
        runCurrent()
        val service = service(manager)
        every { service.foregroundStateVerifier.isForeground(service, any()) } returns false
        try {
            manager.prepareOrderStart(10)
            manager.onOrderStarted(10)
            service.onStartCommand(startIntent(10), 0, 1)
            runCurrent()

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(LocationReportingStatus.INTERRUPTED, manager.status.value)
            verify(exactly = 0) {
                service.continuousAmapLocationManager.startContinuousLocation(any(), any())
            }
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }

            verify(exactly = 1) { controller.start(any(), any(), 10) }
            // A new dispatch before onDestroy proves cleanup released the rejected acceptance.
            manager.onAppVisible()
            verify(exactly = 2) { controller.start(any(), any(), 10) }
            assertEquals(LocationReportingStatus.PREPARING, manager.status.value)
            manager.onAppVisible()
            verify(exactly = 2) { controller.start(any(), any(), 10) }
        } finally {
            manager.stopReporting()
            service.onDestroy()
            runCurrent()
        }
    }

    @Test fun `sticky bootstrap never reads recovery data after an ignored foreground promotion`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        val service = service(manager)
        every { service.foregroundStateVerifier.isForeground(service, any()) } returns false
        try {
            service.onStartCommand(null, 0, 1)
            runCurrent()
            assertTrue(shadowOf(service).isStoppedBySelf)
            coVerify(exactly = 0) { store.read() }
            verify(exactly = 0) {
                service.continuousAmapLocationManager.startContinuousLocation(any(), any())
            }
        } finally {
            service.onDestroy()
            runCurrent()
        }
    }

    @Test fun `delayed account observer cannot rebind an old order before SDK collection starts`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        manager.setAccount(login)
        runCurrent()
        manager.prepareOrderStart(10)
        manager.onOrderStarted(10)
        val service = service(manager)
        // The repository has changed account, but its application-scope observer has not run yet.
        snapshots.value = UserSessionSnapshot(2L, null, UserAccountSession(1, 2, 4, 0L))
        try {
            service.onStartCommand(startIntent(10), 0, 1)
            runCurrent()
            assertEquals(LocationReportingStatus.INTERRUPTED, manager.status.value)

            verify(exactly = 0) { service.continuousAmapLocationManager.startContinuousLocation(any(), any()) }
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        } finally {
            manager.stopReporting()
            service.onDestroy()
            runCurrent()
        }
    }

    @Test fun `account change before a callback blocks upload even before observer cancellation`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        manager.setAccount(login)
        runCurrent()
        manager.prepareOrderStart(10)
        manager.onOrderStarted(10)
        val service = service(manager)
        every { service.runtimeReadiness.hasLocationPermission() } returns true
        every { service.runtimeReadiness.isLocationServiceEnabled() } returns true
        every { service.locationClock.currentTimeMillis() } returns 1_000_000L
        every { service.locationClock.elapsedRealtime() } returns 10_000L
        coEvery { service.locationRepository.addPosition(any(), any(), any(), any()) } returns ApiResult.Success(Unit)
        var collecting = false
        var delivered = false
        val callback = CompletableDeferred<Unit>()
        every { service.continuousAmapLocationManager.startContinuousLocation(any(), any()) } returns flow {
            collecting = true
            callback.await()
            delivered = true
            emit(LocationAcquisition.Success(LocationResult(31.0, 121.0, "network", accuracy = 50f, coordType = "GCJ02",
                locationType = 5, trustedLevel = 1, locationTime = 1_000_000L,
                receivedAt = 1_000_000L, receivedElapsedRealtime = 10_000L)))
            awaitCancellation()
        }
        try {
            service.onStartCommand(startIntent(10), 0, 1)
            runCurrent()
            assertTrue(collecting)
            snapshots.value = UserSessionSnapshot(2L, null, UserAccountSession(1, 2, 4, 0L))
            callback.complete(Unit)
            runCurrent()
            assertTrue(delivered)

            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        } finally {
            callback.complete(Unit)
            manager.stopReporting()
            service.onDestroy()
            runCurrent()
        }
    }

    private fun assertLateBootstrap(fails: Boolean) = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        manager.setAccount(login)
        runCurrent()
        var readEntered = false
        var readJob: Job? = null
        val result = CompletableDeferred<LocationRecoveryRecord?>()
        coEvery { store.read() } coAnswers {
            readJob = currentCoroutineContext().job
            readEntered = true
            // Simulate storage that finishes despite cancellation.
            withContext(NonCancellable) { result.await() }
        }
        val service = service(manager)
        try {
            service.onStartCommand(null, 0, 1)
            runCurrent()
            assertTrue(readEntered)
            manager.prepareOrderStart(10)
            service.onStartCommand(startIntent(10), 0, 2)

            if (fails) result.completeExceptionally(IllegalStateException("old read failed"))
            else result.complete(null)
            runCurrent()
            assertTrue(requireNotNull(readJob).isCompleted)

            assertFalse(shadowOf(service).isStoppedBySelf)
            verify(exactly = 1) { controller.start(any(), any(), 10) }
            verify(exactly = 0) { controller.stop() }
        } finally {
            result.complete(null)
            manager.stopReporting()
            service.onDestroy()
            runCurrent()
        }
    }

    @Test fun `task removal invalidates immediately and delayed storage clear cannot stop new order`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        manager.setAccount(login)
        runCurrent()
        val clearFinished = CompletableDeferred<Unit>()
        coEvery { store.clear(any()) } coAnswers { clearFinished.await() }
        val service = service(manager)
        try {
            manager.prepareOrderStart(10)
            service.onStartCommand(startIntent(10), 0, 1)
            service.onTaskRemoved(null)
            assertTrue(shadowOf(service).isStoppedBySelf)
            verify(exactly = 1) { controller.stop() }
            runCurrent()

            manager.prepareOrderStart(20)
            clearFinished.complete(Unit)
            runCurrent()

            verify(exactly = 1) { controller.stop() }
            assertTrue(keepAlive.acquireOrderTracking(owner, 20))
            verify(exactly = 1) { controller.start(any(), any(), 20) }
        } finally {
            clearFinished.complete(Unit)
            manager.stopReporting()
            service.onDestroy()
            runCurrent()
        }
    }

    @Test fun `empty bootstrap stops an unclaimed service even when a destroyed session still wants recovery`() = runTest {
        val manager = LocationReportingManager(keepAlive, orders, backgroundScope, store)
        manager.setAccount(login)
        runCurrent()
        val previous = service(manager)
        manager.prepareOrderStart(10)
        previous.onStartCommand(startIntent(10), 0, 1)
        previous.onDestroy()
        coEvery { store.read() } returns null
        val restored = service(manager)
        try {
            restored.onStartCommand(null, 0, 2)
            runCurrent()
            assertTrue(shadowOf(restored).isStoppedBySelf)

            manager.onAppVisible()
            verify(exactly = 2) { controller.start(any(), any(), 10) }
        } finally {
            manager.stopReporting()
            restored.onDestroy()
            runCurrent()
        }
    }

    private fun startIntent(orderId: Long) = Intent().apply {
        action = LocationTrackingService.ACTION_ACQUIRE_KEEP_ALIVE
        putExtra(LocationTrackingService.EXTRA_OWNER, owner)
        putExtra(LocationTrackingService.EXTRA_GENERATION, generation)
        putExtra(LocationTrackingService.EXTRA_ORDER_ID, orderId)
    }

    private fun service(manager: LocationReportingManager) =
        Robolectric.buildService(LocationTrackingService::class.java).get().apply {
            // Attach the native Service without running Hilt injection; all ports stay local.
            keepAliveManager = keepAlive
            reportingManager = manager
            continuousAmapLocationManager = mockk(relaxed = true)
            locationRepository = mockk(relaxed = true)
            locationClock = mockk(relaxed = true)
            recoveryStore = store
            userSessionRepository = mockk { every { sessionSnapshot } returns snapshots }
            runtimeReadiness = mockk(relaxed = true)
            foregroundStateVerifier = mockk { every { isForeground(any(), any()) } returns true }
            privacyConsentManager = mockk {
                every { isPrivacyConsented } returns true
            }
        }
}
