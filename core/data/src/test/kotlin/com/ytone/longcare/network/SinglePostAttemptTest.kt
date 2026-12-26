package com.ytone.longcare.network

import com.ytone.longcare.network.interceptor.SinglePostAttempt
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SinglePostAttemptTest {
    @Test fun cancelledQueuedWriterCannotClaimOrWriteLater() = runBlocking {
        val attempt = SinglePostAttempt("owner", 1) { error("A closed request cannot claim the row") }
        val sink = Buffer()
        assertFalse(attempt.closeForWrites())
        val body = attempt.singleUse("encrypted".toRequestBody()) {}
        assertTrue(runCatching { body.writeTo(sink) }.exceptionOrNull() is IOException)
        assertFalse(attempt.recordedSending)
        assertEquals(0L, sink.size)
    }

    @Test fun cancellationWaitsForRoomCommitAndObservesThatTheFinalCheckPreventedWriting() = runBlocking {
        val committing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val attempt = SinglePostAttempt("owner", 1, validateBeforeBytes = { throw IOException("session ended") }) {
            committing.complete(Unit)
            release.await()
        }
        val sink = Buffer()
        val body = attempt.singleUse("encrypted".toRequestBody()) {}
        val writer = async(Dispatchers.Default) { runCatching { body.writeTo(sink) } }
        try {
            withTimeout(5_000) { committing.await() }
            val close = async(start = CoroutineStart.UNDISPATCHED) { attempt.closeForWrites() }
            assertFalse(close.isCompleted)
            release.complete(Unit)
            assertFalse(close.await())
            assertTrue(writer.await().exceptionOrNull() is IOException)
            assertTrue(attempt.recordedSending)
            assertEquals(0L, sink.size)
        } finally {
            release.complete(Unit)
        }
    }
}
