package com.ytone.longcare.features.location.reporting

import com.ytone.longcare.api.LongCareApiService
import com.ytone.longcare.data.repository.ProfileRepositoryImpl
import com.ytone.longcare.domain.facecache.FaceCacheCleaner
import com.ytone.longcare.domain.repository.SessionState
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.features.location.manager.LocationTrackingManager
import com.ytone.longcare.features.location.session.LocationSessionLifecycleObserver
import com.ytone.longcare.model.User
import com.ytone.longcare.model.UserAccountSession
import com.ytone.longcare.model.UserSessionSnapshot
import com.ytone.longcare.model.result.ApiResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocationLogoutIntegrationRegressionTest {
    @Test
    fun `restored login state is delegated but never resumes a location session`() = runTest {
        val restored = UserSessionSnapshot(1L, null, UserAccountSession(1, 2, 7, 0L))
        val sessionFlow = MutableStateFlow(restored)
        val sessionRepository = mockk<UserSessionRepository>()
        every { sessionRepository.sessionSnapshot } returns sessionFlow
        val locationManager = mockk<LocationTrackingManager>(relaxed = true)

        LocationSessionLifecycleObserver(
            applicationScope = backgroundScope,
            userSessionRepository = sessionRepository,
            locationTrackingManager = locationManager,
        ).start()
        runCurrent()

        verify(exactly = 1) { locationManager.onSessionStateChanged(restored) }
        verify(exactly = 0) { locationManager.startTracking(any()) }
    }

    @Test
    fun `same user relogin is delegated even if logout and login are conflated`() = runTest {
        val user = User(companyId = 1, accountId = 2, userId = 7)
        val sessionFlow = MutableStateFlow(UserSessionSnapshot(1L, user, UserAccountSession(1, 2, 7, 0L)))
        val sessionRepository = mockk<UserSessionRepository>()
        every { sessionRepository.sessionSnapshot } returns sessionFlow
        val locationManager = mockk<LocationTrackingManager>(relaxed = true)
        LocationSessionLifecycleObserver(
            applicationScope = backgroundScope,
            userSessionRepository = sessionRepository,
            locationTrackingManager = locationManager,
        ).start()
        runCurrent()

        sessionFlow.value = UserSessionSnapshot(2L, null)
        val switched = UserSessionSnapshot(3L, user, UserAccountSession(1, 2, 7, 1_000L))
        sessionFlow.value = switched
        runCurrent()

        verify(exactly = 1) { locationManager.onSessionStateChanged(switched) }
        verify(exactly = 0) { locationManager.startTracking(any()) }
    }

    @Test
    fun `manual logout stops process location without scheduling recovery work`() = runTest {
        val user = User(companyId = 1, accountId = 2, userId = 7, token = "token")
        val sessionFlow = MutableStateFlow(UserSessionSnapshot(1L, user, UserAccountSession(1, 2, 7, 0L)))
        val loggedOut = UserSessionSnapshot(2L, null)
        val states = MutableStateFlow<SessionState>(SessionState.LoggedIn(user))
        val sessionRepository = mockk<UserSessionRepository>()
        every { sessionRepository.sessionState } returns states
        every { sessionRepository.sessionSnapshot } returns sessionFlow
        coEvery { sessionRepository.logout() } coAnswers {
            sessionFlow.value = loggedOut
            states.value = SessionState.LoggedOut
        }

        val locationManager = mockk<LocationTrackingManager>(relaxed = true)
        val observer = LocationSessionLifecycleObserver(
            applicationScope = backgroundScope,
            userSessionRepository = sessionRepository,
            locationTrackingManager = locationManager,
        )
        observer.start()
        runCurrent()

        val api = mockk<LongCareApiService>()
        coEvery { api.logout() } returns ApiResult.Success(Unit)
        val cleaner = mockk<FaceCacheCleaner>()
        coEvery { cleaner.clearUserFaceArtifacts(any()) } just runs
        ProfileRepositoryImpl(api, sessionRepository, cleaner).logout()
        runCurrent()

        verify(exactly = 1) { locationManager.onSessionStateChanged(loggedOut) }
        coVerify(exactly = 1) { sessionRepository.logout() }
    }
}
