package com.ytone.longcare.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.ytone.longcare.common.diagnostics.CrashReportGateway
import com.ytone.longcare.domain.repository.SessionState
import com.ytone.longcare.model.User
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DefaultUserSessionRepositoryTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test fun `account session survives token refresh and changes on login logout or account replacement`() = runTest {
        var elapsed = 100L
        val tracker = UserSessionTracker { elapsed }
        val repository = DefaultUserSessionRepository(FailingReadDataStore(0), backgroundScope, tracker)
        val a = User(companyId = 1, accountId = 2, userId = 3, token = "original")
        fun scope() = repository.sessionSnapshot.value.accountSession
        repository.login(a)
        val first = requireNotNull(scope())
        assertEquals(100L, first.startedAtElapsedRealtime)

        elapsed = 600L
        val refreshed = a.copy(token = "refreshed")
        repository.updateUser(refreshed)
        assertSame(first, scope())
        repository.login(refreshed)
        val second = requireNotNull(scope())
        assertNotSame(first, second)
        assertEquals(600L, second.startedAtElapsedRealtime)

        val b = refreshed.copy(companyId = 4)
        repository.updateUser(b)
        val third = requireNotNull(scope())
        assertNotSame(second, third)
        assertTrue(third.belongsTo(b))
        repository.logout()
        assertNull(scope())
        repository.login(b)
        assertNotSame(third, scope())
    }

    @Test
    fun `login and logout complete only after durable session update`() = runTest {
        val dataStore =
            PreferenceDataStoreFactory.create(scope = backgroundScope) {
                temporaryFolder.root.resolve("session.preferences_pb")
            }
        val repository = DefaultUserSessionRepository(dataStore, backgroundScope, UserSessionTracker { 0L })
        val user = User(userId = 7, token = "token")

        repository.login(user)
        assertEquals("7", CrashReportGateway.userId)
        assertEquals(
            SessionState.LoggedIn(user),
            repository.sessionState.first { it !is SessionState.Unknown },
        )

        repository.logout()
        assertEquals("0", CrashReportGateway.userId)
        assertEquals(
            SessionState.LoggedOut,
            repository.sessionState.first { it is SessionState.LoggedOut },
        )
    }

    @Test
    fun `persisted identity is restored without a UI collector and account changes stay unmodified`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporaryFolder.root.resolve("restored.preferences_pb")
        }
        dataStore.edit { it[byteArrayPreferencesKey("app_user")] = User(userId = 123).encode() }
        val repository = DefaultUserSessionRepository(dataStore, backgroundScope, UserSessionTracker { 0L })
        repository.sessionState.first { it is SessionState.LoggedIn }
        assertEquals("123", CrashReportGateway.userId)
        repository.login(User(userId = 456))
        assertEquals("456", CrashReportGateway.userId)
        repository.updateUser(User(userId = 456, userName = "Updated"))
        assertEquals("456", CrashReportGateway.userId)
        repository.logout()
        assertEquals("0", CrashReportGateway.userId)
    }

    @Test
    fun `login recovers after a transient read failure and subsequent mutations complete`() = runTest {
        val dataStore = FailingReadDataStore(failuresRemaining = 1)
        val repository = DefaultUserSessionRepository(dataStore, backgroundScope, UserSessionTracker { 0L })
        repository.sessionState.first { it == SessionState.LoggedOut }
        val user = User(userId = 123)

        withTimeout(10_000) { repository.login(user) }
        assertEquals(SessionState.LoggedIn(user), repository.sessionState.value)
        assertEquals("123", CrashReportGateway.userId)
        assertEquals(user, User.ADAPTER.decode(dataStore.data.first()[byteArrayPreferencesKey("app_user")]!!))

        repository.updateUser(user.copy(userName = "Updated"))
        assertEquals("Updated", repository.sessionState.value.user?.userName)
        repository.logout()
        assertEquals(SessionState.LoggedOut, repository.sessionState.value)
        assertEquals("0", CrashReportGateway.userId)
    }

    @Test
    fun `persistent read failure bounds publication wait and releases mutation mutex`() = runTest {
        val dataStore = FailingReadDataStore(failuresRemaining = Int.MAX_VALUE)
        val repository = DefaultUserSessionRepository(dataStore, backgroundScope, UserSessionTracker { 0L })
        testScheduler.runCurrent()
        assertEquals(SessionState.Unknown, repository.sessionState.value)

        withTimeout(10_000) {
            try {
                repository.login(User(userId = 123))
                fail("A failed state publication must be reported to the caller")
            } catch (_: IOException) {
                // The durable write succeeded, but state reads remain unavailable.
                assertEquals(
                    User(userId = 123),
                    User.ADAPTER.decode(dataStore.persisted.value[byteArrayPreferencesKey("app_user")]!!),
                )
                assertEquals(SessionState.Unknown, repository.sessionState.value)
            }
        }
        dataStore.failuresRemaining = 0
        withTimeout(10_000) { repository.login(User(userId = 456)) }
        assertEquals("456", CrashReportGateway.userId)
        repository.logout()
        assertEquals(SessionState.LoggedOut, repository.sessionState.value)
    }

    @Test
    fun `cancelling a publication wait releases the mutex without stopping read recovery`() = runTest {
        val dataStore = FailingReadDataStore(failuresRemaining = Int.MAX_VALUE)
        val repository = DefaultUserSessionRepository(dataStore, backgroundScope, UserSessionTracker { 0L })
        val login = async { repository.login(User(userId = 123)) }
        dataStore.persisted.first { it[byteArrayPreferencesKey("app_user")] != null }
        login.cancelAndJoin()
        assertTrue(login.isCancelled)

        dataStore.failuresRemaining = 0
        withTimeout(10_000) { repository.login(User(userId = 456)) }
        assertEquals("456", CrashReportGateway.userId)
    }

    @Test
    fun `face session invalidates before persistence and same account relogin gets a new generation`() = runTest {
        val persisted = MutableStateFlow(emptyPreferences())
        var writeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val dataStore = object : DataStore<Preferences> {
            override val data = persisted
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                writeGate?.await()
                return transform(persisted.value).also { persisted.value = it }
            }
        }
        val session = UserSessionTracker { 0L }
        val repository = DefaultUserSessionRepository(dataStore, backgroundScope, session)
        val user = User(userId = 7, token = "token")
        repository.login(user)
        val first = requireNotNull(session.sessionGeneration.value)
        repository.updateUser(user.copy(userName = "cosmetic update"))
        assertEquals(first, session.sessionGeneration.value)

        writeGate = kotlinx.coroutines.CompletableDeferred()
        val logout = async { repository.logout() }
        session.sessionGeneration.first { it == null }
        assertEquals(SessionState.LoggedIn(user.copy(userName = "cosmetic update")), repository.sessionState.value)
        assertTrue(!session.isCurrent(first))
        writeGate.complete(Unit)
        logout.await()
        writeGate = null
        repository.login(user)
        val second = requireNotNull(session.sessionGeneration.value)
        assertTrue(second > first)
        repository.login(user)
        assertTrue(requireNotNull(session.sessionGeneration.value) > second)
        val third = session.sessionGeneration.value
        repository.updateUser(user.copy(token = "rotated-token"))
        assertTrue(session.sessionGeneration.value != third)
    }

    @Test
    fun `logged in publication already has a usable face session`() = runTest {
        val store = FailingReadDataStore(0)
        val faceSession = UserSessionTracker { 0L }
        val repository = DefaultUserSessionRepository(store, backgroundScope, faceSession)
        repository.sessionState.first { it == SessionState.LoggedOut }
        val observer = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            repository.sessionState.first { state ->
                if (state is SessionState.LoggedIn) {
                    assertTrue(faceSession.sessionGeneration.value != null)
                    true
                } else false
            }
        }
        repository.login(User(userId = 7, token = "token"))
        observer.await()
    }

    @Test
    fun `matching observation may prepare face session but authentication stays closed until mutation finishes`() {
        val tracker = UserSessionTracker { 0L }
        val user = User(userId = 1)
        tracker.observe(user)
        val old = tracker.sessionSnapshot.value.generation
        tracker.beginChange(user)
        tracker.observe(user)
        assertTrue(tracker.sessionGeneration.value != null)
        assertEquals(null, tracker.sessionSnapshot.value.user)
        tracker.finishChange(user)
        assertEquals(user, tracker.sessionSnapshot.value.user)
        assertTrue(tracker.sessionSnapshot.value.generation > old)
    }

    @Test
    fun `conditional logout cannot clear a relogin with the same user and token`() = runTest {
        val store = FailingReadDataStore(0)
        val repository = DefaultUserSessionRepository(store, backgroundScope, UserSessionTracker { 0L })
        val user = User(companyId = 1, accountId = 2, userId = 3, token = "same-test-token")
        repository.login(user)
        val oldGeneration = repository.sessionSnapshot.value.generation
        repository.login(user)
        assertEquals(null, repository.logoutIfCurrent(oldGeneration))
        assertEquals(user, User.ADAPTER.decode(requireNotNull(store.persisted.value[APP_USER_KEY])))
        val currentGeneration = repository.sessionSnapshot.value.generation
        val loggedOutGeneration = repository.logoutIfCurrent(currentGeneration)
        assertTrue(requireNotNull(loggedOutGeneration) > currentGeneration)
        assertEquals(loggedOutGeneration, repository.sessionSnapshot.value.generation)
        assertEquals(null, repository.sessionSnapshot.value.user)
        assertEquals(null, store.persisted.value[APP_USER_KEY])
    }

    @Test
    fun `conditional logout rechecks after a concurrent login holding the mutation mutex`() = runTest {
        val values = MutableStateFlow(emptyPreferences())
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val store = object : DataStore<Preferences> {
            override val data = values
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                gate?.await()
                return transform(values.value).also { values.value = it }
            }
        }
        val repository = DefaultUserSessionRepository(store, backgroundScope, UserSessionTracker { 0L })
        repository.login(User(userId = 1))
        val oldGeneration = repository.sessionSnapshot.value.generation
        gate = kotlinx.coroutines.CompletableDeferred()
        val login = async { repository.login(User(userId = 2)) }
        repository.sessionSnapshot.first { it.user == null }
        val logout = async { repository.logoutIfCurrent(oldGeneration) }
        gate.complete(Unit)
        login.await()
        assertEquals(null, logout.await())
        assertEquals(2, repository.sessionSnapshot.value.user?.userId)
        assertEquals(2, User.ADAPTER.decode(requireNotNull(values.value[APP_USER_KEY])).userId)
    }

    @Test
    fun `conditional logout checks durable identity instead of clearing unpublished newer credentials`() = runTest {
        val store = FailingReadDataStore(0)
        val repository = DefaultUserSessionRepository(store, backgroundScope, UserSessionTracker { 0L })
        repository.login(User(userId = 1))
        val generation = repository.sessionSnapshot.value.generation
        // Simulate a durable change whose flow publication has not run yet.
        store.edit { it[APP_USER_KEY] = User(userId = 2).encode() }
        assertEquals(null, repository.logoutIfCurrent(generation))
        assertEquals(2, User.ADAPTER.decode(requireNotNull(store.persisted.value[APP_USER_KEY])).userId)
        assertTrue(repository.sessionSnapshot.value.user?.userId != 1)
        repository.sessionSnapshot.first { it.user?.userId == 2 }
    }

    @Test
    fun `committed account switch with delayed publication keeps old credentials and order closed`() = runTest {
        val published = MutableStateFlow(emptyPreferences())
        var durable = published.value
        var publishWrites = true
        val store = object : DataStore<Preferences> {
            override val data = published
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                durable = transform(durable)
                if (publishWrites) published.value = durable
                return durable
            }
        }
        val repository = DefaultUserSessionRepository(store, backgroundScope, UserSessionTracker { 0L })
        val first = User(userId = 1)
        val second = User(userId = 2)
        repository.login(first)
        val oldLogin = requireNotNull(repository.sessionSnapshot.value.accountSession)
        publishWrites = false
        try {
            repository.login(second)
            fail("Missing publication must be reported")
        } catch (_: IOException) {
            assertEquals(second, User.ADAPTER.decode(requireNotNull(durable[APP_USER_KEY])))
            val pending = repository.sessionSnapshot.value
            assertNull(pending.user)
            assertNull(pending.accountSession)
            assertTrue(!pending.isResolved)
        }
        published.value = durable
        val restored = repository.sessionSnapshot.first { it.user == second }
        assertTrue(restored.isResolved)
        assertNotSame(oldLogin, restored.accountSession)
        assertTrue(requireNotNull(restored.accountSession).belongsTo(second))
    }

    @Test
    fun `durable clear never republishes old authentication when session publication times out`() = runTest {
        val values = MutableStateFlow(emptyPreferences())
        var suppressPublication = false
        val store = object : DataStore<Preferences> {
            override val data = values.filter { !suppressPublication }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(values.value).also { values.value = it }
        }
        val repository = DefaultUserSessionRepository(store, backgroundScope, UserSessionTracker { 0L })
        repository.login(User(userId = 1))
        val generation = repository.sessionSnapshot.value.generation
        suppressPublication = true
        try {
            repository.logoutIfCurrent(generation)
            fail("Unpublished logout must not claim completion")
        } catch (_: IOException) {
            assertEquals(null, values.value[APP_USER_KEY])
            assertEquals(null, repository.sessionSnapshot.value.user)
        }
    }

    private class FailingReadDataStore(var failuresRemaining: Int) : DataStore<Preferences> {
        val persisted = MutableStateFlow(emptyPreferences())
        override val data = flow {
            if (failuresRemaining > 0) {
                failuresRemaining--
                throw IOException("Read temporarily unavailable")
            }
            emitAll(persisted)
        }

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(persisted.value).also { persisted.value = it }
    }
}
