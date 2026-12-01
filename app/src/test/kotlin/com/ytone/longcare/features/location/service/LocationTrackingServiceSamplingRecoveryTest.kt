package com.ytone.longcare.features.location.service

import android.app.Application
import android.content.Intent
import android.os.PowerManager
import com.ytone.longcare.common.utils.KLogger
import com.ytone.longcare.domain.location.LocationAccount
import com.ytone.longcare.domain.location.LocationAcquisition
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.domain.location.LocationRecoveryRecord
import com.ytone.longcare.domain.location.LocationRecoveryStore
import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.features.location.manager.LocationTrackingManager
import com.ytone.longcare.features.location.session.LocationSessionLifecycleObserver
import com.ytone.longcare.features.location.core.LocationForegroundServiceController
import com.ytone.longcare.features.location.core.LocationKeepAliveManager
import com.ytone.longcare.features.location.reporting.LocationReportingManager
import com.ytone.longcare.features.location.reporting.LocationReportingStatus
import com.ytone.longcare.features.location.tracker.LocationEventTracker
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.model.ServiceOrderStateModel
import com.ytone.longcare.model.User
import com.ytone.longcare.model.UserAccountSession
import com.ytone.longcare.model.UserSessionSnapshot
import com.ytone.longcare.model.result.ApiResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Actual Service lifecycle and session coordinator; only SDK, runtime conditions and HTTP are ports. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class LocationTrackingServiceSamplingRecoveryTest {
    @Before fun setup() {
        KLogger.updateConfig { enabled = false }
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun teardown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    @Test fun `initial order wait is diagnosed without occupying the sign in location client`() = runTest {
        val events = mutableListOf<Map<String, Any?>>()
        mockkObject(LocationEventTracker)
        every { LocationEventTracker.trackEvent(any(), any(), any(), any()) } answers { events += secondArg<Map<String, Any?>>() }
        withFixture {
            val previousLock = ShadowPowerManager.getLatestWakeLock()
            start(ready = false)
            assertEquals("authorization_wait", events.single()["stage"])
            advanceTimeBy(90_000)
            runCurrent()
            verify(exactly = 0) { service.continuousAmapLocationManager.startContinuousLocation(any(), any()) }
            assertEquals(1, events.size)
            assertSame(previousLock, ShadowPowerManager.getLatestWakeLock())
            manager.onOrderStarted(10)
            runCurrent()
            val finished = events.single { it["stage"] == "authorization_wait_finished" }
            assertEquals("order_ready", finished["reason"])
            assertEquals(90_000L, finished["waitMs"])
            assertEquals(1, subscriptions)
            requireSamplingWakeLock()
        }
    }

    @Test fun `disabled system location pauses collection and resumes without another visible start`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }

            enabled = false
            tick()
            assertEquals(1, subscriptions)
            assertFalse(samplingEnabled)
            assertFalse(activeLock.isHeld)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).lastForegroundNotification != null)
            verify(exactly = 0) { controller.stop() }

            enabled = true
            tick()
            assertEquals(1, subscriptions)
            assertTrue(samplingEnabled)
            requireSamplingWakeLock()
            assertEquals(1, startedSubscriptions)
            sample()
            coVerify(exactly = 2) { service.locationRepository.addPosition(10, any(), any(), any()) }
            verify(exactly = 1) { controller.start(any(), any(), 10) }
            assertEquals(LocationReportingStatus.ACTIVE, manager.status.value)
        }
    }

    @Test fun `error four callbacks do not replace the ongoing SDK subscription`() = runTest {
        withFixture {
            start()
            repeat(8) {
                failure(LocationFailure.NETWORK, errorCode = 4)
                tick()
            }
            assertEquals(1, subscriptions)
            assertEquals(1, startedSubscriptions)
            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }
            assertEquals(LocationReportingStatus.ACTIVE, manager.status.value)
        }
    }

    @Test fun `failed cadence reconciliation interrupts the service without repeated health retries`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            coEvery { service.continuousAmapLocationManager.syncAppVisibility(any()) } throws
                IllegalStateException("SDK cadence restore failed")

            tick()

            assertEquals(0, subscriptions)
            assertEquals(LocationReportingStatus.INTERRUPTED, manager.status.value)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(activeLock.isHeld)
            tick()
            sample()
            coVerify(exactly = 1) { service.continuousAmapLocationManager.syncAppVisibility(any()) }
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        }
    }

    @Test fun `health checks detect a disabled location gate at fifteen seconds`() = runTest {
        withFixture {
            start()
            enabled = false
            advanceTimeBy(14_999L)
            runCurrent()
            assertTrue(samplingEnabled)
            advanceTimeBy(1L)
            runCurrent()
            assertFalse(samplingEnabled)
            assertEquals(1, subscriptions)
            assertFalse(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test fun `resuming sampling on a health tick defers SDK initialization compensation`() = runTest {
        withFixture {
            start()
            enabled = false
            advanceTimeBy(15_000L)
            runCurrent()
            enabled = true
            advanceTimeBy(15_000L)
            runCurrent()
            coVerify(exactly = 1) { service.continuousAmapLocationManager.syncAppVisibility(false) }
            coVerify(exactly = 0) { service.continuousAmapLocationManager.syncAppVisibility(true) }
            advanceTimeBy(15_000L)
            runCurrent()
            coVerify(exactly = 1) { service.continuousAmapLocationManager.syncAppVisibility(true) }
        }
    }

    @Test fun `errors and successful callbacks do not change the subscription after long callback gaps`() = runTest {
        withFixture {
            start()
            repeat(8) { tick() }
            assertEquals(1, subscriptions)
            assertFalse(shadowOf(service).isStoppedBySelf)

            failure(LocationFailure.NETWORK, errorCode = 4)
            repeat(3) { tick() }
            sample()
            repeat(3) { tick() }
            assertEquals(1, subscriptions)
            assertEquals(1, startedSubscriptions)
            verify(exactly = 0) { controller.stop() }
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }
        }
    }

    @Test fun `returning visible resumes a restored location gate immediately without restarting collection`() = runTest {
        withFixture {
            start()
            enabled = false
            tick()
            assertFalse(samplingEnabled)
            enabled = true
            repeat(3) { manager.onAppVisible() }
            runCurrent() // No 30-second tick and no second Service start.
            assertTrue(samplingEnabled)
            assertEquals(1, startedSubscriptions)
            verify(exactly = 1) { controller.start(any(), any(), 10) }
            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, 31.0, 121.0, login) }
        }
    }

    @Test fun `visible refresh cannot enable sampling while the current account is unresolved`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            users.value = UserSessionSnapshot.Unresolved
            tick()
            assertFalse(samplingEnabled)
            assertFalse(activeLock.isHeld)
            manager.onAppVisible()
            runCurrent()
            assertFalse(samplingEnabled)
            sample()
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        }
    }

    @Test fun `visible refresh rechecks revoked permission instead of enabling sampling`() = runTest {
        withFixture {
            start()
            permission = false
            manager.onAppVisible()
            runCurrent()
            assertEquals(0, subscriptions)
            assertTrue(shadowOf(service).isStoppedBySelf)
            sample()
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        }
    }

    @Test fun `pausing cancels an in-flight request and resuming waits for a new sample`() = runTest {
        withFixture {
            var requestCancelled = false
            coEvery { service.locationRepository.addPosition(any(), any(), any(), any()) } coAnswers {
                try { awaitCancellation() }
                finally { requestCancelled = true }
            }
            start()
            advanceTimeBy(15_000L)
            runCurrent()
            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }

            enabled = false
            tick()
            assertTrue(requestCancelled)
            enabled = true
            tick()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }

            coEvery { service.locationRepository.addPosition(any(), any(), any(), any()) } returns ApiResult.Success(Unit)
            sample()
            coVerify(exactly = 2) { service.locationRepository.addPosition(10, any(), any(), any()) }
        }
    }

    @Test fun `five minute callback silence retains the live subscription and a late sample resumes upload`() = runTest {
        withFixture {
            start()
            repeat(10) { tick() }
            assertEquals(1, subscriptions)
            assertEquals(1, startedSubscriptions)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertEquals(LocationReportingStatus.LOCATING, manager.status.value)
            verify(exactly = 0) { controller.stop() }
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
            coVerify(exactly = 1) { service.continuousAmapLocationManager.setSamplingEnabled(any(), true) }
            coVerify(exactly = 0) { service.continuousAmapLocationManager.setSamplingEnabled(any(), false) }

            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }
            assertEquals(LocationReportingStatus.ACTIVE, manager.status.value)
            verify(exactly = 1) { controller.start(any(), any(), 10) }
            repeat(3) { tick() }
            assertEquals(1, subscriptions)
            assertEquals(1, startedSubscriptions)
            assertFalse(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test fun `idle entry and exit preserve the SDK subscription regardless of battery exemption`() = runTest {
        for (exempt in listOf(false, true)) {
            withFixture {
                val power = shadowOf(service.getSystemService(PowerManager::class.java))
                power.setIsDeviceIdleMode(true)
                power.setIgnoringBatteryOptimizations(service.packageName, exempt)
                start()
                repeat(10) { tick() }
                assertEquals(1, subscriptions)
                assertEquals(1, startedSubscriptions)
                assertTrue(shadowOf(service).lastForegroundNotification != null)
                coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }

                power.setIsDeviceIdleMode(false)
                tick()
                sample()
                coVerify(exactly = 1) { service.locationRepository.addPosition(10, 31.0, 121.0, login) }
                assertEquals(LocationReportingStatus.ACTIVE, manager.status.value)
                assertEquals(1, startedSubscriptions)
                verify(exactly = 1) { controller.start(any(), any(), 10) }
                verify(exactly = 0) { controller.stop() }
            }
        }
    }

    @Test fun `permission loss stops collection and a later permission grant cannot revive the old collector`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            permission = false
            tick()
            assertEquals(0, subscriptions)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(activeLock.isHeld)
            permission = true
            tick()
            assertEquals(0, subscriptions)
            assertFalse(activeLock.isHeld)
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        }
    }

    @Test fun `privacy withdrawal terminates the active order collector`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            consent = false
            tick()
            assertEquals(0, subscriptions)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(activeLock.isHeld)
            sample()
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        }
    }

    @Test fun `unknown login state pauses instead of ending the order and resumes when identity is confirmed`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            users.value = UserSessionSnapshot.Unresolved
            tick()
            assertEquals(1, subscriptions)
            assertFalse(samplingEnabled)
            assertFalse(activeLock.isHeld)
            assertFalse(shadowOf(service).isStoppedBySelf)
            users.value = UserSessionSnapshot(2L, user, login)
            tick()
            assertEquals(1, subscriptions)
            assertTrue(samplingEnabled)
            requireSamplingWakeLock()
            assertEquals(1, startedSubscriptions)
            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }
            verify(exactly = 1) { controller.start(any(), any(), 10) }
        }
    }

    @Test fun `ending an order cancels its collector before a late callback can upload`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            manager.onOrderEnded(10)
            runCurrent()
            assertEquals(0, subscriptions)
            assertFalse(activeLock.isHeld)
            tick()
            sample()
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
            verify(exactly = 1) { controller.stop() }
        }
    }

    @Test fun `active sampling renews the same bounded CPU lock only at the renewal deadline`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            val wakeLock = shadowOf(activeLock)
            assertFalse(wakeLock.isReferenceCounted)
            assertEquals(1, wakeLock.timesHeld)
            repeat(8) { sample() }
            assertEquals("SDK callbacks must not acquire repeatedly", 1, wakeLock.timesHeld)

            advanceTimeBy(119_999L)
            runCurrent()
            sample()
            assertEquals(1, wakeLock.timesHeld)
            advanceTimeBy(1L)
            runCurrent()
            assertSame(activeLock, requireSamplingWakeLock())
            assertEquals(2, wakeLock.timesHeld)
            repeat(8) { sample() }
            assertEquals(2, wakeLock.timesHeld)

            advanceTimeBy(120_000L)
            runCurrent()
            assertSame(activeLock, requireSamplingWakeLock())
            assertEquals("Long orders renew beyond the first 180-second timeout", 3, wakeLock.timesHeld)
            assertEquals(1, subscriptions)

            manager.stopReporting()
            runCurrent()
            assertEquals(0, subscriptions)
            assertFalse(activeLock.isHeld)
        }
    }

    @Test fun `platform timeout releases the CPU lock if service health checks cannot run`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            // Advance Android's clock alone: no coroutine health check can renew the lease.
            ShadowSystemClock.advanceBy(Duration.ofMillis(179_999L))
            assertTrue(activeLock.isHeld)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2L))
            assertFalse(activeLock.isHeld)
            assertEquals(1, shadowOf(activeLock).timesHeld)
        }
    }

    @Test fun `switching order releases the old lock without old collector cleanup releasing the new one`() = runTest {
        withFixture {
            start()
            val previousLock = requireSamplingWakeLock()
            start(orderId = 11)
            val currentLock = requireSamplingWakeLock()
            if (previousLock !== currentLock) assertFalse(previousLock.isHeld)
            assertEquals(2, startedSubscriptions)
            runCurrent()
            assertTrue(currentLock.isHeld)
            sample()
            coVerify(exactly = 0) { service.locationRepository.addPosition(10, any(), any(), any()) }
            coVerify(exactly = 1) { service.locationRepository.addPosition(11, any(), any(), any()) }

            manager.onOrderEnded(11)
            runCurrent()
            assertFalse(currentLock.isHeld)
        }
    }

    @Test fun `removing the task releases its CPU lock and cannot resume on a late callback`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()
            service.onTaskRemoved(null)
            runCurrent()
            assertFalse(activeLock.isHeld)
            assertEquals(0, subscriptions)
            assertTrue(shadowOf(service).isStoppedBySelf)
            tick()
            sample()
            assertFalse(activeLock.isHeld)
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        }
    }

    @Test fun `logout or account switch cancels the old collector without accepting late callbacks`() = runTest {
        for (replacement in listOf<User?>(null, User(companyId = 1, accountId = 2, userId = 4))) {
            withFixture {
                start()
                val activeLock = requireSamplingWakeLock()

                val nextLogin = replacement?.let { UserAccountSession(it.companyId, it.accountId, it.userId, testScheduler.currentTime) }
                users.value = UserSessionSnapshot(2L, replacement, nextLogin)
                manager.setAccount(nextLogin)
                runCurrent()
                assertEquals(0, subscriptions)
                assertFalse(activeLock.isHeld)
                tick()
                sample()
                coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
                verify(exactly = 1) { controller.stop() }
            }
        }
    }

    @Test fun `credential refresh keeps the owner while same user relogin drops its buffered upload and lock`() = runTest {
        withFixture {
            LocationSessionLifecycleObserver(backgroundScope, service.userSessionRepository, LocationTrackingManager(manager)).start()
            start()
            val previousLock = requireSamplingWakeLock()
            sample()
            advanceTimeBy(1_000)
            users.value = UserSessionSnapshot(2L, user.copy(token = "refreshed"), login)
            sample()
            tick()
            coVerify(exactly = 2) { service.locationRepository.addPosition(10, any(), any(), login) }
            assertSame(previousLock, requireSamplingWakeLock())

            sample() // This third point is waiting for the next 30-second dispatch.
            val nextLogin = UserAccountSession(login.companyId, login.accountId, login.userId, testScheduler.currentTime)
            users.value = UserSessionSnapshot(3L, null)
            users.value = UserSessionSnapshot(4L, user, nextLogin)
            runCurrent()
            assertEquals(0, subscriptions)
            assertFalse(previousLock.isHeld)
            assertEquals(LocationReportingStatus.IDLE, manager.status.value)
            verify(exactly = 1) { controller.stop() }
            tick()
            coVerify(exactly = 2) { service.locationRepository.addPosition(any(), any(), any(), any()) }
            assertEquals(null, manager.pendingRecovery.value)

            start(ready = false)
            sample()
            coVerify(exactly = 0) { service.locationRepository.addPosition(10, any(), any(), nextLogin) }
            manager.onOrderStarted(10)
            runCurrent()
            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), nextLogin) }
        }
    }

    @Test fun `service destruction cancels collection and rejects late callbacks`() = runTest {
        withFixture {
            start()
            val activeLock = requireSamplingWakeLock()

            service.onDestroy()
            runCurrent()
            assertEquals(0, subscriptions)
            assertFalse(activeLock.isHeld)
            tick()
            sample()
            coVerify(exactly = 0) { service.locationRepository.addPosition(any(), any(), any(), any()) }
        }
    }

    @Test fun `sticky recreation with location disabled retains the order and resumes inside the existing service`() = runTest {
        withFixture {
            val previousLock = ShadowPowerManager.getLatestWakeLock()
            enabled = false
            restore()
            assertEquals(1, subscriptions)
            assertFalse(samplingEnabled)
            assertSame(previousLock, ShadowPowerManager.getLatestWakeLock())
            assertFalse(shadowOf(service).isStoppedBySelf)
            verify(exactly = 0) { controller.start(any(), any(), any()) }

            enabled = true
            tick()
            assertTrue(samplingEnabled)
            requireSamplingWakeLock()
            sample()
            coVerify(exactly = 1) { service.locationRepository.addPosition(10, any(), any(), any()) }
            verify(exactly = 0) { controller.start(any(), any(), any()) }
        }
    }

    private suspend fun TestScope.withFixture(block: suspend Fixture.() -> Unit) {
        val fixture = Fixture(this)
        try { fixture.block() }
        finally {
            fixture.manager.stopReporting()
            fixture.service.onDestroy()
            runCurrent()
        }
    }

    private class Fixture(private val scope: TestScope) {
        val controller = mockk<LocationForegroundServiceController>(relaxed = true)
        private val keepAlive = LocationKeepAliveManager(controller)
        private val orders = mockk<OrderRepository>()
        private val store = mockk<LocationRecoveryStore>(relaxed = true)
        val manager = LocationReportingManager(keepAlive, orders, scope.backgroundScope, store)
        val user = User(companyId = 1, accountId = 2, userId = 3)
        val login = UserAccountSession(user.companyId, user.accountId, user.userId, 0L)
        val users = MutableStateFlow(UserSessionSnapshot(1L, user, login))
        private val samples = MutableSharedFlow<LocationAcquisition>(extraBufferCapacity = 1)
        var enabled = true
        var permission = true
        var consent = true
        var subscriptions = 0
        var startedSubscriptions = 0
        var samplingEnabled = true
        var lastCallback = 0L
        private var owner = ""
        private var generation = 0L
        val service = Robolectric.buildService(LocationTrackingService::class.java).get()
        val testScheduler get() = scope.testScheduler

        init {
            every { controller.start(any(), any(), any()) } answers {
                owner = firstArg()
                generation = secondArg()
            }
            coEvery { store.read() } returns null
            coEvery { orders.getOrderState(any()) } coAnswers { awaitCancellation() }
            service.apply {
                keepAliveManager = keepAlive
                reportingManager = manager
                continuousAmapLocationManager = mockk(relaxed = true)
                locationRepository = mockk(relaxed = true)
                locationClock = mockk()
                recoveryStore = store
                userSessionRepository = mockk { every { sessionSnapshot } returns users }
                runtimeReadiness = mockk {
                    every { hasLocationPermission() } answers { permission }
                    every { isLocationServiceEnabled() } answers { enabled }
                }
                privacyConsentManager = mockk { every { isPrivacyConsented } answers { consent } }
                foregroundStateVerifier = mockk { every { isForeground(any(), any()) } returns true }
            }
            every { service.locationClock.currentTimeMillis() } answers { WALL_START + testScheduler.currentTime }
            every { service.locationClock.elapsedRealtime() } answers { testScheduler.currentTime }
            every { service.continuousAmapLocationManager.startContinuousLocation(any(), any()) } answers {
                samplingEnabled = secondArg()
                flow {
                    subscriptions += 1
                    startedSubscriptions += 1
                    lastCallback = testScheduler.currentTime
                    try { emitAll(samples) }
                    finally { subscriptions -= 1 }
                }
            }
            coEvery { service.continuousAmapLocationManager.setSamplingEnabled(any(), any()) } coAnswers {
                val enabled = secondArg<Boolean>()
                if (!samplingEnabled && enabled) lastCallback = testScheduler.currentTime
                samplingEnabled = enabled
            }
            coEvery { service.continuousAmapLocationManager.isSamplingStalled(any()) } coAnswers {
                samplingEnabled && testScheduler.currentTime - lastCallback >= 90_000L
            }
            coEvery { service.locationRepository.addPosition(any(), any(), any(), any()) } returns ApiResult.Success(Unit)
            manager.setAccount(login)
        }

        fun start(ready: Boolean = true, orderId: Long = 10) {
            scope.runCurrent()
            manager.prepareOrderStart(orderId)
            if (ready) manager.onOrderStarted(orderId)
            service.onStartCommand(Intent().apply {
                action = LocationTrackingService.ACTION_ACQUIRE_KEEP_ALIVE
                putExtra(LocationTrackingService.EXTRA_OWNER, owner)
                putExtra(LocationTrackingService.EXTRA_GENERATION, generation)
                putExtra(LocationTrackingService.EXTRA_ORDER_ID, orderId)
            }, 0, 1)
            scope.runCurrent()
            assertEquals(if (ready) 1 else 0, subscriptions)
        }

        fun requireSamplingWakeLock(): PowerManager.WakeLock {
            val wakeLock = requireNotNull(ShadowPowerManager.getLatestWakeLock())
            assertEquals("longcare:LocationSampling", shadowOf(wakeLock).tag)
            assertTrue("An authorized foreground collector must hold its CPU lock", wakeLock.isHeld)
            return wakeLock
        }

        fun restore() {
            coEvery { store.read() } returns LocationRecoveryRecord(LocationAccount(1, 2, 3), 10, "restored-order")
            coEvery { orders.getOrderState(10) } returns ApiResult.Success(
                ServiceOrderStateModel(10, ServiceOrderStateModel.STATE_IN_PROGRESS),
            )
            service.onStartCommand(null, 0, 1)
            scope.runCurrent()
        }

        fun tick() {
            scope.advanceTimeBy(30_000L)
            scope.runCurrent()
        }

        suspend fun sample() {
            val value = location()
            lastCallback = testScheduler.currentTime
            samples.emit(LocationAcquisition.Success(value))
            scope.runCurrent()
        }

        suspend fun failure(reason: LocationFailure, errorCode: Int) {
            lastCallback = testScheduler.currentTime
            samples.emit(LocationAcquisition.Failure(reason, location().copy(errorCode = errorCode)))
            scope.runCurrent()
        }

        fun location() = LocationResult(
            latitude = 31.0,
            longitude = 121.0,
            provider = "network",
            accuracy = 50f,
            coordType = "GCJ02",
            locationType = 5,
            trustedLevel = 1,
            locationTime = WALL_START + testScheduler.currentTime,
            receivedAt = WALL_START + testScheduler.currentTime,
            receivedElapsedRealtime = testScheduler.currentTime,
        )

        private companion object { const val WALL_START = 1_000_000L }
    }
}
