package com.ytone.longcare.features.location.core

import com.ytone.longcare.domain.location.*
import com.ytone.longcare.domain.repository.UserSessionRepository
import kotlinx.coroutines.flow.MutableStateFlow
import com.ytone.longcare.features.location.manager.ContinuousAmapLocationManager
import com.ytone.longcare.features.location.manager.SingleAmapLocationSource
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.model.UserAccountSession
import com.ytone.longcare.model.UserSessionSnapshot
import io.mockk.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DefaultLocationFacadeCancellationTest {
    private val manager = mockk<ContinuousAmapLocationManager>()
    private val singleSource = mockk<SingleAmapLocationSource>()
    private val readiness = mockk<LocationRuntimeReadiness> {
        every { hasLocationPermission() } returns true
        every { isLocationServiceEnabled() } returns true
    }
    private val session = MutableStateFlow(UserSessionSnapshot(1L, null, UserAccountSession(1, 2, 1, 0L)))
    private val users = mockk<UserSessionRepository> { every { sessionSnapshot } returns session }
    private val facade = DefaultLocationFacade(manager, singleSource, readiness, users)

    @Test fun `each action requests new location and failures never return old success`() = runTest {
        val success = LocationAcquisition.Success(LocationResult(30.0, 120.0, "test"))
        val failure = LocationAcquisition.Failure(LocationFailure.TIMEOUT)
        coEvery { singleSource.acquireCurrentLocation(1L) } returnsMany listOf(success, failure)
        assertEquals(success, facade.acquireCurrentLocation())
        assertEquals(failure, facade.acquireCurrentLocation())
        coVerify(exactly = 2) { singleSource.acquireCurrentLocation(1L) }
    }

    @Test fun `denied permission and disabled location never start SDK`() = runTest {
        every { readiness.hasLocationPermission() } returns false
        assertEquals(LocationAcquisition.Failure(LocationFailure.PERMISSION), facade.acquireCurrentLocation())
        every { readiness.hasLocationPermission() } returns true
        every { readiness.isLocationServiceEnabled() } returns false
        assertEquals(LocationAcquisition.Failure(LocationFailure.SERVICE_DISABLED), facade.acquireCurrentLocation())
        coVerify(exactly = 0) { singleSource.acquireCurrentLocation(1L) }
    }

    @Test fun `permission revoked during request discards result`() = runTest {
        coEvery { singleSource.acquireCurrentLocation(1L) } coAnswers {
            every { readiness.hasLocationPermission() } returns false
            LocationAcquisition.Success(LocationResult(30.0, 120.0, "test"))
        }
        assertEquals(LocationAcquisition.Failure(LocationFailure.PERMISSION), facade.acquireCurrentLocation())
    }

    @Test fun `cancellation propagates to the caller`() = runTest {
        coEvery { singleSource.acquireCurrentLocation(1L) } throws CancellationException("SDK request cancelled")
        try {
            facade.acquireCurrentLocation()
            fail("Cancellation expected")
        } catch (cancelled: CancellationException) {
            assertEquals("SDK request cancelled", cancelled.message)
        }
    }
    @Test fun `account change cancels in flight SDK work`() = runTest {
        var released = false
        coEvery { singleSource.acquireCurrentLocation(1L) } coAnswers {
            try { kotlinx.coroutines.awaitCancellation() } finally { released = true }
        }
        val request = async { facade.acquireCurrentLocation() }
        runCurrent()
        session.value = UserSessionSnapshot(2L, null)
        runCurrent()
        assertTrue(request.isCancelled)
        assertTrue(released)
    }

    @Test fun `service order request checks permission before SDK and after result`() = runTest {
        every { readiness.hasLocationPermission() } returns false
        assertEquals(LocationAcquisition.Failure(LocationFailure.PERMISSION), facade.acquireServiceOrderLocation())
        coVerify(exactly = 0) { manager.acquireServiceOrderLocation() }
        every { readiness.hasLocationPermission() } returns true
        coEvery { manager.acquireServiceOrderLocation() } coAnswers {
            every { readiness.hasLocationPermission() } returns false
            LocationAcquisition.Success(LocationResult(30.0, 120.0, "test"))
        }
        assertEquals(LocationAcquisition.Failure(LocationFailure.PERMISSION), facade.acquireServiceOrderLocation())
        coVerify(exactly = 1) { manager.acquireServiceOrderLocation() }
    }

    @Test fun `account change cancels service order request without touching continuous client`() = runTest {
        var cleaned = false
        coEvery { manager.acquireServiceOrderLocation() } coAnswers {
            try { kotlinx.coroutines.awaitCancellation() } finally { cleaned = true }
        }
        val request = async { facade.acquireServiceOrderLocation() }
        runCurrent()
        session.value = UserSessionSnapshot(2L, null, UserAccountSession(1, 2, 2, 0L))
        runCurrent()
        assertTrue(request.isCancelled)
        assertTrue(cleaned)
    }

    @Test fun `logged out order cannot borrow a warm point or submit one`() = runTest {
        session.value = UserSessionSnapshot(2L, null)
        assertEquals(LocationAcquisition.Failure(LocationFailure.UNAVAILABLE), facade.acquireServiceOrderLocation())
        assertEquals(LocationFailure.UNAVAILABLE, facade.serviceOrderLocationFailure(LocationResult(30.0, 120.0, "test")))
        coVerify(exactly = 0) { manager.acquireServiceOrderLocation() }
    }

    @Test fun `same account relogin during acquisition discards the completed result`() = runTest {
        coEvery { manager.acquireServiceOrderLocation() } coAnswers {
            session.value = UserSessionSnapshot(2L, null, UserAccountSession(1, 2, 1, 0L))
            LocationAcquisition.Success(LocationResult(30.0, 120.0, "test"))
        }
        val request = async { facade.acquireServiceOrderLocation() }
        runCurrent()
        assertTrue(request.isCancelled)
    }

    @Test fun `submission revalidates the account boundary even within the warm window`() {
        mockkStatic(android.os.SystemClock::class)
        try {
            every { android.os.SystemClock.elapsedRealtime() } returns 1_002L
            val now = System.currentTimeMillis()
            val sample = LocationResult(30.0, 120.0, "test", accuracy = 800f, coordType = "GCJ02",
                locationType = 5, trustedLevel = 1, locationTime = now, receivedAt = now,
                receivedElapsedRealtime = 1_001L, sourceElapsedRealtime = 1_000L)
            assertNull(facade.serviceOrderLocationFailure(sample))
            assertEquals(LocationFailure.PRECISION, facade.serviceOrderLocationFailure(sample.copy(accuracy = 801f)))
            assertTrue(facade.isUsable(sample))
            session.value = UserSessionSnapshot(2L, null, UserAccountSession(1, 2, 1, 1_000L))
            assertEquals(LocationFailure.QUALITY, facade.serviceOrderLocationFailure(sample))
            assertFalse(facade.isUsable(sample))
            val fresh = sample.copy(sourceElapsedRealtime = 1_001L)
            assertNull(facade.serviceOrderLocationFailure(fresh))
            assertTrue(facade.isUsable(fresh))
            val ambiguous = fresh.copy(locationType = 2, sourceElapsedRealtime = 0L)
            assertEquals(LocationFailure.QUALITY, facade.serviceOrderLocationFailure(ambiguous))
            assertFalse(facade.isUsable(ambiguous))
            session.value = UserSessionSnapshot(3L, null)
            assertFalse(facade.isUsable(fresh))
        } finally {
            unmockkStatic(android.os.SystemClock::class)
        }
    }
}
