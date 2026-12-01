package com.ytone.longcare.features.location.core

import android.os.SystemClock
import com.ytone.longcare.domain.location.LocationAcquisition
import com.ytone.longcare.domain.location.LocationFacade
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.domain.location.LocationQuality
import com.ytone.longcare.domain.location.LocationRuntimeReadiness
import com.ytone.longcare.domain.location.ServiceOrderLocationQuality
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.features.location.manager.ContinuousAmapLocationManager
import com.ytone.longcare.features.location.manager.SingleAmapLocationSource
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.model.UserAccountSession
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

@Singleton
class DefaultLocationFacade @Inject constructor(
    private val manager: ContinuousAmapLocationManager,
    private val singleSource: SingleAmapLocationSource,
    private val readiness: LocationRuntimeReadiness,
    private val userSessionRepository: UserSessionRepository,
) : LocationFacade {
    override suspend fun acquireCurrentLocation(): LocationAcquisition = acquire { session ->
        singleSource.acquireCurrentLocation(session.firstSourceElapsedRealtime)
    }

    override suspend fun acquireServiceOrderLocation(): LocationAcquisition = acquire { manager.acquireServiceOrderLocation() }

    private suspend fun acquire(requestLocation: suspend (UserAccountSession) -> LocationAcquisition): LocationAcquisition = coroutineScope<LocationAcquisition> {
        readinessFailure()?.let { return@coroutineScope LocationAcquisition.Failure(it) }
        val sessions = userSessionRepository.sessionSnapshot
        val session = sessions.value.accountSession ?: return@coroutineScope LocationAcquisition.Failure(LocationFailure.UNAVAILABLE)
        val request = async { requestLocation(session) }
        val accountChanged = async {
            sessions.first { it.accountSession !== session }
        }
        try {
            select<LocationAcquisition> {
                request.onAwait { result ->
                    if (sessions.value.accountSession !== session) {
                        throw CancellationException("Location account changed")
                    }
                    readinessFailure()?.let { LocationAcquisition.Failure(it) } ?: result
                }
                accountChanged.onAwait { throw CancellationException("Location account changed") }
            }
        } finally {
            request.cancel()
            accountChanged.cancel()
        }
    }

    override fun isUsable(location: LocationResult): Boolean {
        val session = userSessionRepository.sessionSnapshot.value.accountSession ?: return false
        return readinessFailure() == null && LocationQuality.rejection(
            location, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            notBeforeElapsedRealtime = session.firstSourceElapsedRealtime,
        ) == null && userSessionRepository.sessionSnapshot.value.accountSession === session
    }

    override fun serviceOrderLocationFailure(location: LocationResult): LocationFailure? {
        readinessFailure()?.let { return it }
        val session = userSessionRepository.sessionSnapshot.value.accountSession ?: return LocationFailure.UNAVAILABLE
        val rejection = ServiceOrderLocationQuality.rejection(
            location, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            notBeforeElapsedRealtime = session.firstSourceElapsedRealtime,
        )
        if (userSessionRepository.sessionSnapshot.value.accountSession !== session) return LocationFailure.UNAVAILABLE
        return rejection?.let { ServiceOrderLocationQuality.failure(location, it) }
    }

    private fun readinessFailure(): LocationFailure? = when {
        !readiness.hasLocationPermission() -> LocationFailure.PERMISSION
        !readiness.isLocationServiceEnabled() -> LocationFailure.SERVICE_DISABLED
        else -> null
    }
}
