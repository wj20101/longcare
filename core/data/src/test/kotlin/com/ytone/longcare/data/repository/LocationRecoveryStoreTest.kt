package com.ytone.longcare.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.ytone.longcare.domain.location.LocationAccount
import com.ytone.longcare.domain.location.LocationRecoveryRecord
import com.ytone.longcare.model.User
import com.ytone.longcare.model.UserAccountSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocationRecoveryStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val user = User(companyId = 1, accountId = 2, userId = 3)
    private val record = LocationRecoveryRecord(LocationAccount(1, 2, 3), 10, "session-10")

    @Test fun `only identity persists and account switch rejects late writes`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporaryFolder.root.resolve("location.preferences_pb")
        }
        val tracker = UserSessionTracker { 0L }
        val sessions = DefaultUserSessionRepository(data, backgroundScope, tracker)
        val recovery = DataStoreLocationRecoveryStore(data, tracker)
        assertNull(recovery.read())
        recovery.save(record, UserAccountSession(1, 2, 3, 0L))
        assertNull(recovery.read())
        sessions.login(user)
        val login = requireNotNull(sessions.sessionSnapshot.value.accountSession)
        recovery.save(record, login)
        assertEquals(record, recovery.read())
        sessions.updateUser(user.copy(userName = "cosmetic update"))
        assertEquals(record, recovery.read())
        sessions.updateUser(user.copy(token = "rotated credential"))
        assertEquals("Same account credential refresh must retain recovery", record, recovery.read())
        sessions.login(user)
        recovery.save(record, login)
        assertNull("A queued write cannot resurrect recovery after a same-account login", recovery.read())
        sessions.login(user.copy(accountId = 4))
        assertNull(recovery.read())
        recovery.save(record, login)
        assertNull("An old account write must not restore tracking", recovery.read())
    }

    @Test fun `logout clears recovery atomically and old owner cannot clear new owner`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporaryFolder.root.resolve("logout.preferences_pb")
        }
        val tracker = UserSessionTracker { 0L }
        val sessions = DefaultUserSessionRepository(data, backgroundScope, tracker)
        sessions.login(user)
        val login = requireNotNull(sessions.sessionSnapshot.value.accountSession)
        val recovery = DataStoreLocationRecoveryStore(data, tracker)
        recovery.save(record, login)
        val newer = record.copy(orderId = 11, sessionId = "session-11")
        recovery.save(newer, login)
        recovery.clear(record.sessionId)
        assertEquals(newer, recovery.read())
        sessions.logout()
        assertNull(recovery.read())
        recovery.save(newer, login)
        assertNull(recovery.read())
    }

    @Test fun `queued recovery save follows the outcome of a racing login transaction`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporaryFolder.root.resolve("queued.preferences_pb")
        }
        val tracker = UserSessionTracker { 0L }
        val sessions = DefaultUserSessionRepository(data, backgroundScope, tracker)
        sessions.login(user)
        val login = requireNotNull(sessions.sessionSnapshot.value.accountSession)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gated = object : DataStore<Preferences> by data {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                entered.complete(Unit)
                release.await()
                return data.updateData(transform)
            }
        }
        val recovery = DataStoreLocationRecoveryStore(gated, tracker)
        val saving = async { recovery.save(record, login) }
        entered.await()
        tracker.beginChange(user, newLogin = true)
        release.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(saving.isCompleted)
        assertNull(recovery.read())
        tracker.finishChange(user, previousLogin = login)
        saving.await()
        assertEquals(record, recovery.read())

        tracker.beginChange(user, newLogin = true)
        val late = async { recovery.save(record.copy(orderId = 11), login) }
        testScheduler.runCurrent()
        assertFalse(late.isCompleted)
        tracker.finishChange(user)
        late.await()
        assertEquals(record, recovery.read())
    }
}
