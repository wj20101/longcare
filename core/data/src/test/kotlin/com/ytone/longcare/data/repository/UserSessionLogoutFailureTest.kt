package com.ytone.longcare.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.ytone.longcare.domain.location.LocationAccount
import com.ytone.longcare.domain.location.LocationRecoveryRecord
import com.ytone.longcare.model.User
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class UserSessionLogoutFailureTest {
    @Test fun `aborted logout relogin and account switch retain the active order until logout commits`() = runTest {
        val values = MutableStateFlow(emptyPreferences())
        var failWrite = false
        lateinit var repository: DefaultUserSessionRepository
        val store = object : DataStore<Preferences> {
            override val data = values
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                val next = transform(values.value)
                if (failWrite) {
                    val pending = repository.sessionSnapshot.value
                    assertNull(pending.user)
                    assertNull(pending.accountSession)
                    assertFalse("An uncommitted account change must only pause tracking", pending.isResolved)
                    throw IOException("test disk write failure")
                }
                values.value = next
                return next
            }
        }
        val tracker = UserSessionTracker { 0L }
        repository = DefaultUserSessionRepository(store, backgroundScope, tracker)
        val user = User(userId = 1)
        repository.login(user)
        val originalLogin = requireNotNull(repository.sessionSnapshot.value.accountSession)
        val recovery = DataStoreLocationRecoveryStore(store, tracker)
        val order = LocationRecoveryRecord(LocationAccount(user.companyId, user.accountId, user.userId), 7L, "active-order")
        recovery.save(order, originalLogin)
        failWrite = true
        try {
            repository.logoutIfCurrent(repository.sessionSnapshot.value.generation)
            fail("Aborted transaction must not claim logout completion")
        } catch (_: IOException) {
            assertEquals(user, User.ADAPTER.decode(requireNotNull(values.value[APP_USER_KEY])))
            assertEquals(user, repository.sessionSnapshot.value.user)
            assertSame(originalLogin, repository.sessionSnapshot.value.accountSession)
            assertEquals(order, recovery.read())
        }
        for (attempt in listOf(user, user.copy(userId = 2))) {
            try {
                repository.login(attempt)
                fail("An aborted login must propagate the storage failure")
            } catch (_: IOException) {
                assertEquals(user, repository.sessionSnapshot.value.user)
            }
            assertSame(originalLogin, repository.sessionSnapshot.value.accountSession)
            assertEquals(order, recovery.read())
        }
        failWrite = false
        assertNotNull(repository.logoutIfCurrent(repository.sessionSnapshot.value.generation))
        assertNull(repository.sessionSnapshot.value.user)
        assertNull(values.value[APP_USER_KEY])
        assertNull(recovery.read())
    }

    @Test fun `failed login before first durable read keeps recovery pending`() = runTest {
        val persisted = User(userId = 3)
        val read = CompletableDeferred<Unit>()
        val store = object : DataStore<Preferences> {
            override val data = flow {
                read.await()
                emit(preferencesOf(APP_USER_KEY to persisted.encode()))
            }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("test disk failure")
        }
        val repository = DefaultUserSessionRepository(store, backgroundScope, UserSessionTracker { 0L })
        try {
            repository.login(User(userId = 2))
            fail("The failed write must reach the caller")
        } catch (_: IOException) {
            assertFalse(repository.sessionSnapshot.value.isResolved)
        }
        read.complete(Unit)
        assertEquals(persisted, repository.sessionSnapshot.first { it.isResolved }.user)
    }

    @Test fun `cancellation with an uncertain clear outcome never reopens old authentication`() = runTest {
        val values = MutableStateFlow(emptyPreferences())
        var cancelWrite = false
        val store = object : DataStore<Preferences> {
            override val data = values
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                val next = transform(values.value)
                if (cancelWrite) throw CancellationException("test uncertain commit")
                values.value = next
                return next
            }
        }
        val repository = DefaultUserSessionRepository(store, backgroundScope, UserSessionTracker { 0L })
        repository.login(User(userId = 1))
        cancelWrite = true
        try {
            repository.logoutIfCurrent(repository.sessionSnapshot.value.generation)
            fail("Cancellation must propagate instead of returning a completion stamp")
        } catch (_: CancellationException) {
            assertNull(repository.sessionSnapshot.value.user)
            assertFalse(repository.sessionSnapshot.value.isResolved)
        }
        values.value = emptyPreferences()
        assertNull(repository.sessionSnapshot.first { it.isResolved }.accountSession)
    }

}
