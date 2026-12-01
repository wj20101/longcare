package com.ytone.longcare.data.repository

import com.ytone.longcare.domain.faceauth.FaceVerificationSession
import com.ytone.longcare.domain.repository.SessionState
import com.ytone.longcare.model.User
import com.ytone.longcare.model.UserAccountSession
import com.ytone.longcare.model.UserSessionSnapshot
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** No network or session-repository dependency: safe to invalidate before a session write. */
@Singleton
class UserSessionTracker internal constructor(private val elapsedRealtime: () -> Long) : FaceVerificationSession {
    @Inject constructor() : this(android.os.SystemClock::elapsedRealtime)

    private val lock = Any()
    private var identity: List<Any?>? = null
    private var generation = 0L
    private var accountSession: UserAccountSession? = null
    private var changing = false
    private var mutationInProgress = false
    private var pendingIdentity: List<Any?>? = null
    private var observedState: SessionState = SessionState.Unknown
    private val mutableGeneration = MutableStateFlow<Long?>(null)
    override val sessionGeneration = mutableGeneration.asStateFlow()
    private val mutableSnapshot = MutableStateFlow(UserSessionSnapshot.Unresolved)
    internal val sessionSnapshot = mutableSnapshot.asStateFlow()
    internal val credentials = TencentCredentialCache()
    internal val orderInfo = OrderInfoMemoryCache()

    internal fun observe(user: User?) = synchronized(lock) {
        val matchesPending = !changing || user.identity() == pendingIdentity
        if (mutationInProgress || matchesPending) {
            observedState = user?.let { SessionState.LoggedIn(it) } ?: SessionState.LoggedOut
        }
        // Publish the matching session before login state can create its screens.
        if (matchesPending) {
            changing = false
            pendingIdentity = null
            publish(user)
        }
    }

    internal fun beginChange(nextUser: User? = null, newLogin: Boolean = false): UserAccountSession? = synchronized(lock) {
        val previousLogin = accountSession
        changing = true
        mutationInProgress = true
        pendingIdentity = nextUser.identity()
        if (newLogin || accountSession?.belongsTo(nextUser) != true) accountSession = null
        invalidate()
        previousLogin
    }

    internal fun finishChange(user: User?, previousLogin: UserAccountSession? = null) = synchronized(lock) {
        mutationInProgress = false
        changing = false
        pendingIdentity = null
        if (previousLogin?.belongsTo(user) == true) accountSession = previousLogin
        publish(user)
    }

    // Decide under the same lock as observe: DataStore publication may race a timeout or rollback.
    internal fun finishPersistedChange(
        expected: SessionState? = null,
        previousLogin: UserAccountSession? = null,
        requireNewObservation: Boolean = false,
    ) = synchronized(lock) {
        val state = expected ?: observedState
        val resolved = state != SessionState.Unknown && state == observedState && (!requireNewObservation || !changing)
        if (resolved) finishChange(state.user, previousLogin)
        else {
            observedState = SessionState.Unknown
            mutationInProgress = false
            pendingIdentity = state.user.identity()
            changing = state != SessionState.Unknown
        }
    }

    internal fun matches(user: User?): Boolean = synchronized(lock) {
        !changing && identity == user.identity()
    }

    internal fun requireCurrent(expected: Long) {
        if (!isCurrent(expected)) throw CancellationException("User session changed")
    }

    internal fun invalidateOrderInfo(orderId: Long, expectedGeneration: Long?) = synchronized(lock) {
        // Check and invalidate under the same lock as login/logout. A late mutation from
        // the previous operator must not evict or interrupt the new operator's reads.
        if (expectedGeneration != null && isCurrent(expectedGeneration)) orderInfo.invalidate(orderId)
    }

    private fun publish(user: User?) {
        if (!mutationInProgress) {
            if (user == null) accountSession = null
            else if (accountSession?.belongsTo(user) != true) {
                accountSession = UserAccountSession(user.companyId, user.accountId, user.userId, elapsedRealtime())
            }
        }
        val next = user.identity()
        if (next != identity) {
            invalidate()
            identity = next
            if (next != null) mutableGeneration.value = generation
        }
        publishSnapshot(user)
    }

    private fun publishSnapshot(user: User?) {
        mutableSnapshot.value = UserSessionSnapshot(
            generation, user.takeUnless { mutationInProgress }, accountSession,
            isResolved = !mutationInProgress || accountSession != null,
        )
    }

    private fun invalidate() {
        identity = null
        generation++
        mutableGeneration.value = null
        publishSnapshot(null)
        credentials.clear()
        orderInfo.clear()
    }

    private fun User?.identity(): List<Any?>? = this?.let {
        listOf(it.companyId, it.accountId, it.userId, it.token)
    }
}
