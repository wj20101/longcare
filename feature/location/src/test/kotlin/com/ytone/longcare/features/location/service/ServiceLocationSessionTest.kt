package com.ytone.longcare.features.location.service

import android.os.SystemClock
import com.ytone.longcare.common.utils.KLogger
import com.ytone.longcare.common.diagnostics.DiagnosticEventTracker
import com.ytone.longcare.model.UserAccountSession
import com.ytone.longcare.features.location.reporting.LocationClock
import com.ytone.longcare.features.location.reporting.LocationReportingSession
import com.ytone.longcare.features.location.reporting.LocationSampleEvaluator
import com.ytone.longcare.features.location.tracker.LocationEventTracker
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.model.result.ApiResult
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServiceLocationSessionTest {
    private data class UploadDiagnostic(val extras: Map<String, Any?>, val userId: String, val remote: Boolean)
    private data class UploadErrorDiagnostic(val event: LocationEventTracker.EventType, val userId: String)
    private val uploadDiagnostics = mutableListOf<UploadDiagnostic>()
    private val uploadErrors = mutableListOf<UploadErrorDiagnostic>()
    private val healthDiagnostics = mutableListOf<UploadDiagnostic>()
    private val account = UserAccountSession(1, 2, 3, 0L)
    @Before
    fun setup() {
        KLogger.updateConfig { enabled = false }
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { elapsed }
        every { SystemClock.uptimeMillis() } answers { elapsed }
        mockkObject(DiagnosticEventTracker)
        every { DiagnosticEventTracker.currentUserId() } returns "3"
        mockkObject(LocationEventTracker)
        every { LocationEventTracker.trackError(any(), any(), any(), any()) } answers {
            uploadErrors += UploadErrorDiagnostic(firstArg(), arg(3))
        }
        every { LocationEventTracker.trackEvent(any(), any(), any(), any()) } answers {
            if (firstArg<LocationEventTracker.EventType>() == LocationEventTracker.EventType.API_UPLOAD_RESUMED) {
                uploadDiagnostics += UploadDiagnostic(secondArg(), arg(3), arg(2))
            } else if (firstArg<LocationEventTracker.EventType>() == LocationEventTracker.EventType.REPORTING_HEALTH) {
                healthDiagnostics += UploadDiagnostic(secondArg(), arg(3), arg(2))
            }
        }
    }

    @After
    fun cleanup() = unmockkAll()

    @Test
    fun `final summaries distinguish interrupted collection from an ended order`() = runTest {
        val active = LocationReportingSession(1, "active", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val interrupted = backgroundScope.launch { executor(active, samples) { ApiResult.Success(Unit) }.run() }
        runCurrent()
        interrupted.cancelAndJoin()
        assertEquals("collector_interrupted", healthDiagnostics.single().extras["reason"])
        val ended = LocationReportingSession(2, "ended", account).apply { setEnabled(true) }
        val endedJob = backgroundScope.launch { executor(ended, Channel(Channel.UNLIMITED)) { ApiResult.Success(Unit) }.run() }
        runCurrent()
        ended.invalidate()
        endedJob.cancelAndJoin()
        assertEquals(2, healthDiagnostics.size)
        assertEquals(listOf("active", "ended"), healthDiagnostics.map { it.extras["sessionId"] })
        assertTrue(healthDiagnostics.all { it.extras["stage"] == "finished" })
        assertFalse(healthDiagnostics.last().extras["reason"] == "collector_interrupted")
        assertTrue(uploadErrors.isEmpty())
    }

    @Test
    fun `fresh source points continue reporting each interval across GPS and device wall clock changes`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<LocationResult>()
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                uploaded += it
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(elapsed, clock),
                samplingEnabled = MutableStateFlow(LocationSamplingState(true, elapsed)),
                elapsedRealtime = { elapsed }).run()
        }
        runCurrent()
        // Reproduce the online six-minute window; GPS and phone clocks may diverge in either direction.
        repeat(13) { index ->
            val point = sample().let { it.copy(provider = "gps", locationType = 1,
                locationTime = it.receivedAt + if (index % 2 == 0) 5_000L else -60_000L,
                sourceElapsedRealtime = it.receivedElapsedRealtime) }
            samples.send(point)
            runCurrent()
            assertEquals(index + 1, uploaded.size)
            assertEquals(point, uploaded.last())
            if (index < 12) {
                advanceBy(30_000L)
                if (index == 5) now -= 120_000L
            }
        }
        job.cancelAndJoin()
        assertTrue(uploadErrors.isEmpty())
        assertTrue(healthDiagnostics.none { it.extras["reason"] == "sample_rejected" })
        assertEquals(13, uploaded.map { it.sourceElapsedRealtime }.distinct().size)
    }

    @Test
    fun `inactive gate never uploads`() = runTest {
        val gate = LocationReportingSession(1, "owner", account)
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        val job = backgroundScope.launch { executor(gate, samples) { uploads++; ApiResult.Success(Unit) }.run() }
        samples.send(sample())
        runCurrent()
        assertEquals(0, uploads)
        job.cancel()
    }

    @Test
    fun `repeated business and network failures do not change business state or retry a point`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        val job = backgroundScope.launch {
            executor(gate, samples) {
                uploads++
                when (uploads) {
                    1, 2 -> ApiResult.Failure(400, "business error")
                    3 -> ApiResult.Exception(IllegalStateException("offline"))
                    else -> ApiResult.Success(Unit)
                }
            }.run()
        }
        repeat(4) {
            samples.send(sample())
            runCurrent()
            assertEquals(it + 1, uploads)
            assertTrue(gate.canUpload())
            if (it < 3) advanceBy(30_000)
        }
        job.cancel()
    }

    @Test
    fun `first successful HTTP upload is reported once and routine uploads enter the final summary`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        val job = backgroundScope.launch {
            executor(gate, samples) {
                uploads++
                elapsed += 25L
                ApiResult.Success(Unit)
            }.run()
        }
        repeat(4) {
            samples.send(sample().copy(requestId = "sdk-request-$it"))
            runCurrent()
            if (it < 3) advanceBy(30_000L)
        }
        assertEquals(4, uploads)
        val first = uploadDiagnostics.single()
        assertEquals("first_success", first.extras["stage"])
        assertEquals(1L, first.extras["orderId"])
        assertEquals("owner", first.extras["sessionId"])
        assertEquals(25L, first.extras["requestMs"])
        assertEquals(25L, first.extras["successGapMs"])
        assertEquals(8f, first.extras["accuracy"])
        assertEquals(5, first.extras["locationType"])
        assertEquals("3", first.userId)
        assertTrue(first.remote)
        assertTrue(healthDiagnostics.isEmpty())
        job.cancelAndJoin()
        val finished = healthDiagnostics.single()
        assertEquals("finished", finished.extras["stage"])
        assertEquals("cb=0,rej=0,ok=4,fail=0,cancel=0,reuse=0", finished.extras["counts"])
    }

    @Test
    fun `healthy uploads are aggregated by the existing five minute health tick`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val diagnostics = LocationReportingDiagnostics(1, "owner", "3", elapsedRealtime = { elapsed })
        var uploads = 0
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), { uploads++; ApiResult.Success(Unit) },
                LocationSampleEvaluator(0, clock), samplingEnabled = MutableStateFlow(LocationSamplingState(true)),
                elapsedRealtime = { elapsed }, diagnostics = diagnostics).run()
        }
        repeat(11) {
            samples.send(sample())
            runCurrent()
            diagnostics.onHealthTick(null)
            if (it < 10) advanceBy(30_000L)
        }
        assertEquals(11, uploads)
        assertEquals("first_success", uploadDiagnostics.single().extras["stage"])
        val summary = healthDiagnostics.single()
        assertEquals("summary", summary.extras["stage"])
        assertEquals("healthy", summary.extras["reason"])
        assertEquals("cb=0,rej=0,ok=11,fail=0,cancel=0,reuse=0", summary.extras["counts"])
        assertTrue(uploadErrors.isEmpty())
        job.cancelAndJoin()
        assertEquals(listOf("summary", "finished"), healthDiagnostics.map { it.extras["stage"] })
    }

    @Test
    fun `throwing status observer cannot turn HTTP successes into upload failures or stop later points`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        var observerCalls = 0
        val job = backgroundScope.launch {
            executor(gate, samples, onResult = {
                observerCalls++
                error("notification unavailable")
            }) { uploads++; ApiResult.Success(Unit) }.run()
        }
        repeat(3) {
            samples.send(sample())
            runCurrent()
            if (it < 2) advanceBy(30_000L)
        }
        assertEquals(3, uploads)
        assertEquals(3, observerCalls)
        assertTrue(job.isActive)
        assertEquals(listOf("first_success"), uploadDiagnostics.map { it.extras["stage"] })
        assertEquals(listOf(LocationEventTracker.EventType.REPORTING_TASK_ERROR), uploadErrors.map { it.event })
        job.cancel()
    }

    @Test
    fun `HTTP failures and later successes retain counts and maximum gap without recovery spam`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        val job = backgroundScope.launch {
            executor(gate, samples) {
                when (++uploads) {
                    2 -> ApiResult.Failure(400, "rejected")
                    3 -> ApiResult.Exception(IllegalStateException("offline"))
                    else -> ApiResult.Success(Unit)
                }
            }.run()
        }
        repeat(5) {
            samples.send(sample())
            runCurrent()
            if (it < 4) advanceBy(30_000L)
        }
        assertEquals(5, uploads)
        assertEquals(listOf("first_success"), uploadDiagnostics.map { it.extras["stage"] })
        assertEquals(listOf(LocationEventTracker.EventType.API_UPLOAD_BUSINESS_ERROR), uploadErrors.map { it.event })
        assertTrue(gate.canUpload())
        job.cancelAndJoin()
        val finished = healthDiagnostics.single()
        assertEquals("finished", finished.extras["stage"])
        assertEquals(90_003L, finished.extras["maxSuccessGapMs"])
        assertEquals("cb=0,rej=0,ok=3,fail=2,cancel=0,reuse=0", finished.extras["counts"])
    }

    @Test
    fun `first success after an adapter failure preserves both outcomes in the run summary`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var attempts = 0
        val job = backgroundScope.launch {
            executor(gate, samples) {
                if (++attempts == 1) error("adapter unavailable")
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample())
        runCurrent()
        assertTrue(uploadDiagnostics.isEmpty())
        advanceBy(30_000L)
        samples.send(sample())
        runCurrent()
        assertEquals("first_success", uploadDiagnostics.single().extras["stage"])
        assertEquals(2, attempts)
        assertEquals(listOf(LocationEventTracker.EventType.API_UPLOAD_FATAL_ERROR), uploadErrors.map { it.event })
        job.cancelAndJoin()
        assertEquals("cb=0,rej=0,ok=1,fail=1,cancel=0,reuse=0", healthDiagnostics.single().extras["counts"])
    }

    @Test
    fun `success after sixty second callback silence retains the HTTP gap in the summary without retries`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        val job = backgroundScope.launch {
            executor(gate, samples) { uploads++; ApiResult.Success(Unit) }.run()
        }
        samples.send(sample())
        runCurrent()
        advanceBy(59_998L)
        assertEquals(1, uploads)
        samples.send(sample())
        runCurrent()
        assertEquals("A gap below the diagnostic threshold remains a routine success", 1, uploadDiagnostics.size)
        advanceBy(59_999L)
        assertEquals(2, uploads)
        samples.send(sample())
        runCurrent()
        assertEquals(3, uploads)
        assertEquals(listOf("first_success"), uploadDiagnostics.map { it.extras["stage"] })
        job.cancelAndJoin()
        assertEquals(60_000L, healthDiagnostics.single().extras["maxSuccessGapMs"])
        assertEquals("cb=0,rej=0,ok=3,fail=0,cancel=0,reuse=0", healthDiagnostics.single().extras["counts"])
    }

    @Test
    fun `default Android elapsed realtime includes deep sleep in successful upload gap`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var platformElapsed = 1_000L
        every { SystemClock.elapsedRealtime() } answers { platformElapsed }
        val job = backgroundScope.launch {
            // Deliberately omit the injected lambda to exercise the production clock default.
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                platformElapsed += 10L
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock), samplingEnabled = MutableStateFlow(LocationSamplingState(true))).run()
        }
        samples.send(sample())
        runCurrent()
        // No coroutine time advances: a fresh SDK callback must wake an elapsed-realtime deadline.
        platformElapsed += 300_000L
        samples.send(sample())
        runCurrent()
        assertEquals(listOf("first_success"), uploadDiagnostics.map { it.extras["stage"] })
        assertTrue(uploadDiagnostics.all { it.extras["requestMs"] == 10L })
        job.cancelAndJoin()
        assertEquals(300_010L, healthDiagnostics.single().extras["maxSuccessGapMs"])
        assertEquals("cb=0,rej=0,ok=2,fail=0,cancel=0,reuse=0", healthDiagnostics.single().extras["counts"])
    }

    @Test
    fun `self cancelled HTTP clears pending diagnosis and allows the next fresh point`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val diagnostics = LocationReportingDiagnostics(1, "owner", "3", elapsedRealtime = { elapsed })
        val results = mutableListOf<ApiResult<Unit>>()
        var uploads = 0
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                if (++uploads == 1) throw CancellationException("adapter cancelled")
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock), samplingEnabled = MutableStateFlow(LocationSamplingState(true)),
                onUploadResult = { results += it }, elapsedRealtime = { elapsed }, diagnostics = diagnostics).run()
        }
        samples.send(sample())
        runCurrent()
        assertTrue(job.isActive)
        assertTrue(results.isEmpty())
        advanceBy(60_000L)
        diagnostics.onHealthTick(null)
        val gap = healthDiagnostics.single()
        assertFalse(gap.extras["reason"] == "api_pending")
        assertEquals(null, gap.extras["requestMs"])
        assertEquals("cb=0,rej=0,ok=0,fail=0,cancel=1,reuse=0", gap.extras["counts"])

        samples.send(sample())
        runCurrent()
        assertEquals(2, uploads)
        assertTrue(results.single() is ApiResult.Success)
        assertTrue(uploadErrors.isEmpty())
        job.cancelAndJoin()
        assertEquals("finished", healthDiagnostics.last().extras["stage"])
        assertEquals("cb=0,rej=0,ok=1,fail=0,cancel=1,reuse=0", healthDiagnostics.last().extras["counts"])
    }

    @Test
    fun `all upload failure paths keep run identity while account invalidation is pending`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val response = CompletableDeferred<Unit>()
        var attempts = 0
        val job = backgroundScope.launch {
            executor(gate, samples) {
                when (++attempts) {
                    1 -> { response.await(); ApiResult.Failure(400, "rejected") }
                    2 -> ApiResult.Exception(IllegalStateException("offline"))
                    else -> error("adapter failure")
                }
            }.run()
        }
        samples.send(sample())
        runCurrent()
        every { DiagnosticEventTracker.currentUserId() } returns "4"
        response.complete(Unit)
        runCurrent()
        repeat(2) {
            advanceBy(30_000L)
            samples.send(sample())
            runCurrent()
        }
        assertEquals(listOf(
            LocationEventTracker.EventType.API_UPLOAD_BUSINESS_ERROR,
        ), uploadErrors.map { it.event })
        assertTrue(uploadErrors.all { it.userId == "3" })
        job.cancel()
    }

    @Test
    fun `late successful HTTP response after order end does not report upload recovery`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val response = CompletableDeferred<Unit>()
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) {
            executor(gate, samples) {
                withContext(NonCancellable) { response.await() }
                ApiResult.Success(Unit)
            }.run()
        }
        gate.attach(job)
        job.start()
        samples.send(sample())
        runCurrent()
        gate.invalidate()
        response.complete(Unit)
        runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(uploadDiagnostics.isEmpty())
    }

    @Test
    fun `account switch invalidation discards an old account late successful HTTP response`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val response = CompletableDeferred<Unit>()
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) {
            executor(gate, samples) {
                withContext(NonCancellable) { response.await() }
                ApiResult.Success(Unit)
            }.run()
        }
        gate.attach(job)
        job.start()
        samples.send(sample())
        runCurrent()
        every { DiagnosticEventTracker.currentUserId() } returns "4"
        gate.invalidate()
        response.complete(Unit)
        runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(uploadDiagnostics.isEmpty())
    }

    @Test
    fun `successful diagnostic keeps the identity captured before an asynchronous HTTP response`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val response = CompletableDeferred<Unit>()
        val job = backgroundScope.launch {
            executor(gate, samples) { response.await(); ApiResult.Success(Unit) }.run()
        }
        samples.send(sample())
        runCurrent()
        // The delivery gateway drops this old identity if account cancellation has not yet arrived.
        every { DiagnosticEventTracker.currentUserId() } returns "4"
        response.complete(Unit)
        runCurrent()
        assertEquals("3", uploadDiagnostics.single().userId)
        job.cancel()
    }

    @Test
    fun `stop cancels in flight upload before Android onDestroy and blocks late samples`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        var cancelled = false
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) {
            executor(gate, samples) {
                uploads++
                try { awaitCancellation() } finally { cancelled = true }
            }.run()
        }
        gate.attach(job)
        job.start()
        samples.send(sample())
        runCurrent()
        gate.invalidate()
        assertTrue(job.isCancelled)
        assertFalse(gate.canUpload())
        samples.send(sample())
        runCurrent()
        assertTrue(cancelled)
        assertEquals(1, uploads)
    }

    @Test
    fun `stop before lazy collector attachment prevents it from starting`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        var ran = false
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) { ran = true }
        gate.invalidate()
        gate.attach(job)
        job.start()
        runCurrent()
        assertFalse(ran)
        assertTrue(job.isCancelled)
    }

    @Test
    fun `order ending during sample validation prevents HTTP dispatch`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        every { clock.elapsedRealtime() } answers {
            gate.invalidate()
            elapsed
        }
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) {
            executor(gate, samples) { uploads++; ApiResult.Success(Unit) }.run()
        }
        gate.attach(job)
        job.start()
        samples.send(sample())
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(0, uploads)
    }

    @Test
    fun `late upload response from ended order is ignored while the next order uploads normally`() = runTest {
        val previous = LocationReportingSession(1, "old-owner", account).apply { setEnabled(true) }
        val previousSamples = Channel<LocationResult>(Channel.UNLIMITED)
        val finishPrevious = CompletableDeferred<Unit>()
        val previousJob = backgroundScope.launch(start = CoroutineStart.LAZY) {
            executor(previous, previousSamples) {
                withContext(NonCancellable) { finishPrevious.await() }
                ApiResult.Failure(400, "late result")
            }.run()
        }
        previous.attach(previousJob)
        previousJob.start()
        previousSamples.send(sample())
        runCurrent()
        previous.invalidate()

        val next = LocationReportingSession(2, "new-owner", account).apply { setEnabled(true) }
        val nextSamples = Channel<LocationResult>(Channel.UNLIMITED)
        var nextUploads = 0
        val nextJob = backgroundScope.launch {
            executor(next, nextSamples) { nextUploads++; ApiResult.Success(Unit) }.run()
        }
        nextSamples.send(sample())
        runCurrent()
        finishPrevious.complete(Unit)
        runCurrent()
        assertEquals(1, nextUploads)
        assertTrue(next.canUpload())
        verify(exactly = 0) {
            LocationEventTracker.trackError(LocationEventTracker.EventType.API_UPLOAD_BUSINESS_ERROR, any(), any(), any())
        }
        nextJob.cancel()
    }

    @Test
    fun `one current candidate replaces action bursts without queueing or parallel uploads`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val finishFirst = CompletableDeferred<Unit>()
        val uploaded = mutableListOf<Double>()
        val job = backgroundScope.launch {
            executor(gate, samples) {
                uploaded += it.latitude
                if (uploaded.size == 1) finishFirst.await()
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample(31.0))
        runCurrent()
        samples.send(sample(31.1))
        runCurrent()
        samples.send(sample(31.2))
        runCurrent()
        samples.send(sample(31.3))
        runCurrent()
        finishFirst.complete(Unit)
        runCurrent()
        assertEquals(listOf(31.0), uploaded)
        samples.send(sample(31.4))
        runCurrent()
        assertEquals(listOf(31.0), uploaded)
        advanceBy(30_000)
        assertEquals(listOf(31.0, 31.4), uploaded)
        advanceBy(30_000)
        assertEquals("A consumed candidate must never be replayed", listOf(31.0, 31.4), uploaded)
        job.cancel()
    }

    @Test
    fun `stalled upload is cancelled within one reporting period and fresh samples continue`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var attempts = 0
        var cancelled = false
        val results = mutableListOf<ApiResult<Unit>>()
        val job = backgroundScope.launch {
            executor(gate, samples, onResult = { results += it }) {
                attempts++
                if (attempts == 1) {
                    try { awaitCancellation() } finally { cancelled = true }
                }
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample())
        runCurrent()
        // The next callback may precede timeout by 1 ms. It stays the current candidate,
        // then uploads at the same period boundary after the timed-out request is joined.
        advanceBy(29_999)
        samples.send(sample())
        runCurrent()
        advanceBy(1)
        assertTrue("A stalled upload must not silently occupy all following callbacks", cancelled)
        assertTrue(gate.canUpload())
        assertEquals(2, attempts)
        assertTrue(results.first() is ApiResult.Exception)
        assertTrue(results.last() is ApiResult.Success)
        job.cancel()
    }

    @Test
    fun `invalid and pre session locations never upload`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        val job = backgroundScope.launch {
            ServiceLocationSession(
                gate, samples.receiveAsFlow(), { uploads++; ApiResult.Success(Unit) },
                LocationSampleEvaluator(elapsed + 10, clock),
                samplingEnabled = MutableStateFlow(LocationSamplingState(true)),
            ).run()
        }
        samples.send(sample(Double.NaN))
        runCurrent()
        samples.send(sample())
        runCurrent()
        assertEquals(0, uploads)
        job.cancel()
    }

    @Test
    fun `sample waiting behind slow upload is rechecked and never uploaded after expiry`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val finishFirst = CompletableDeferred<Unit>()
        var uploads = 0
        val job = backgroundScope.launch {
            executor(gate, samples) {
                uploads++
                if (uploads == 1) finishFirst.await()
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample())
        runCurrent()
        samples.send(sample())
        runCurrent()
        now += 61_000
        elapsed += 61_000
        finishFirst.complete(Unit)
        advanceBy(30_000)
        assertEquals(1, uploads)
        samples.send(sample())
        runCurrent()
        assertEquals(2, uploads)
        job.cancel()
    }

    @Test
    fun `reporting drops low precision samples and recovers without ending the order`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Float>()
        val job = backgroundScope.launch {
            executor(gate, samples) { uploaded += it.accuracy; ApiResult.Success(Unit) }.run()
        }
        listOf(2_000f, 800.01f, 550f, 800f).forEach {
            samples.send(sample().copy(accuracy = it))
            runCurrent()
        }
        assertEquals(listOf(550f), uploaded)
        advanceBy(30_000)
        assertEquals(listOf(550f, 800f), uploaded)
        assertTrue(gate.canUpload())
        job.cancel()
    }

    @Test
    fun `SDK callbacks just before each period are sampled without losing every other period`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var uploads = 0
        val job = backgroundScope.launch {
            executor(gate, samples) { uploads++; ApiResult.Success(Unit) }.run()
        }
        samples.send(sample())
        runCurrent()
        assertEquals(1, uploads)
        repeat(4) { period ->
            advanceBy(29_998)
            samples.send(sample())
            runCurrent()
            assertEquals(period + 1, uploads)
            advanceBy(1)
            assertEquals(period + 2, uploads)
        }
        job.cancel()
    }

    @Test
    fun `cancellation releases the sole upstream subscription and in flight HTTP`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        var subscriptions = 0
        var releases = 0
        var uploadCancelled = false
        val source = flow {
            subscriptions++
            try {
                emit(sample())
                awaitCancellation()
            } finally { releases++ }
        }
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, source, {
                try { awaitCancellation() } finally { uploadCancelled = true }
            }, LocationSampleEvaluator(0, clock), samplingEnabled = MutableStateFlow(LocationSamplingState(true))).run()
        }
        runCurrent()
        assertEquals(1, subscriptions)
        job.cancel()
        runCurrent()
        assertEquals(1, releases)
        assertTrue(uploadCancelled)
    }

    @Test
    fun `unexpected upload failure does not kill SDK subscription or next reporting period`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var attempts = 0
        val job = backgroundScope.launch {
            executor(gate, samples) {
                attempts++
                if (attempts == 1) error("unexpected adapter failure")
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample())
        runCurrent()
        assertTrue(job.isActive)
        samples.send(sample())
        advanceBy(30_000)
        assertEquals(2, attempts)
        assertTrue(job.isActive)
        job.cancel()
    }

    @Test
    fun `finite source completes with one subscription and release without replaying last sample`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        var subscriptions = 0
        var releases = 0
        var uploads = 0
        val source = flow {
            subscriptions++
            try { emit(sample()) } finally { releases++ }
        }
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, source, { uploads++; ApiResult.Success(Unit) },
                LocationSampleEvaluator(0, clock), samplingEnabled = MutableStateFlow(LocationSamplingState(true))).run()
        }
        runCurrent()
        assertEquals(1, subscriptions)
        assertEquals(1, uploads)
        assertEquals(1, releases)
        advanceBy(30_000)
        assertTrue(job.isCompleted)
        assertEquals(1, uploads)
        assertEquals(1, releases)
    }

    @Test
    fun `fresh callback after deep sleep bypasses expired cooldown without uptime advancing`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Double>()
        val job = backgroundScope.launch {
            executor(gate, samples) { uploaded += it.latitude; ApiResult.Success(Unit) }.run()
        }
        samples.send(sample(31.0))
        runCurrent()
        samples.send(sample(31.1))
        runCurrent()
        assertEquals(listOf(31.0), uploaded)
        // Deep sleep advances elapsedRealtime and wall time, while Handler/coroutine time does not.
        elapsed += 300_000L
        now += 300_000L
        samples.send(sample(31.2))
        runCurrent()
        assertEquals(listOf(31.0, 31.2), uploaded)
        job.cancel()
    }

    @Test
    fun `fresh callback also cancels an elapsed HTTP deadline after deep sleep`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        var attempts = 0
        var activeRequests = 0
        var maximumRequests = 0
        var cancelled = false
        val results = mutableListOf<ApiResult<Unit>>()
        val job = backgroundScope.launch {
            executor(gate, samples, onResult = { results += it }) {
                activeRequests++
                maximumRequests = maxOf(maximumRequests, activeRequests)
                try {
                    if (++attempts == 1) awaitCancellation()
                    ApiResult.Success(Unit)
                } finally {
                    activeRequests--
                    cancelled = true
                }
            }.run()
        }
        samples.send(sample())
        runCurrent()
        elapsed += 300_000L
        now += 300_000L
        samples.send(sample())
        runCurrent()
        assertTrue(cancelled)
        assertEquals(2, attempts)
        assertEquals(1, maximumRequests)
        assertTrue(results.first() is ApiResult.Exception)
        assertTrue(results.last() is ApiResult.Success)
        job.cancel()
    }

    @Test
    fun `HTTP completion after elapsed deadline cannot report a late success`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val finishFirst = CompletableDeferred<Unit>()
        val results = mutableListOf<ApiResult<Unit>>()
        val job = backgroundScope.launch {
            executor(gate, samples, onResult = { results += it }) {
                finishFirst.await()
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample())
        runCurrent()
        elapsed += 300_000L
        now += 300_000L
        finishFirst.complete(Unit)
        runCurrent()
        assertTrue(results.single() is ApiResult.Exception)
        assertTrue(uploadDiagnostics.isEmpty())
        job.cancel()
    }

    @Test
    fun `delayed consumption preserves an on time HTTP completion and its actual success gap`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val finishFirst = CompletableDeferred<Unit>()
        val results = mutableListOf<ApiResult<Unit>>()
        val job = backgroundScope.launch {
            executor(gate, samples, onResult = { results += it }) {
                finishFirst.await()
                elapsed += 25L
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample())
        runCurrent()
        finishFirst.complete(Unit)
        // Queue a stall after the HTTP coroutine completes, before its consumer resumes.
        backgroundScope.launch {
            elapsed += 300_000L
            now += 300_000L
        }
        runCurrent()
        assertTrue(results.single() is ApiResult.Success)
        assertTrue(uploadErrors.isEmpty())
        assertEquals(25L, uploadDiagnostics.single().extras["requestMs"])

        samples.send(sample())
        runCurrent()
        assertEquals(2, results.size)
        assertTrue(results.all { it is ApiResult.Success })
        assertEquals(listOf("first_success"), uploadDiagnostics.map { it.extras["stage"] })
        job.cancelAndJoin()
        assertEquals(300_026L, healthDiagnostics.last().extras["maxSuccessGapMs"])
    }

    @Test
    fun `sampling pause clears pending candidate cancels HTTP and resumes only on a fresh point`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val enabled = MutableStateFlow(LocationSamplingState(true, elapsed))
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val results = mutableListOf<ApiResult<Unit>>()
        val uploaded = mutableListOf<Double>()
        var cancelled = false
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                uploaded += it.latitude
                if (uploaded.size == 1) {
                    try { awaitCancellation() } finally { cancelled = true }
                }
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock), onUploadResult = { results += it },
                elapsedRealtime = { elapsed }, samplingEnabled = enabled).run()
        }
        samples.send(sample(31.0))
        runCurrent()
        samples.send(sample(31.1))
        runCurrent()
        enabled.value = enabled.value.copy(enabled = false)
        runCurrent()
        assertTrue(cancelled)
        samples.send(sample(31.2))
        advanceBy(30_000L)
        enabled.value = LocationSamplingState(true, elapsed)
        runCurrent()
        assertEquals(listOf(31.0), uploaded)
        assertTrue(results.isEmpty())
        samples.send(sample(31.3))
        runCurrent()
        assertEquals(listOf(31.0, 31.3), uploaded)
        assertEquals(1, results.size)
        job.cancel()
    }

    @Test
    fun `resuming rejects pre resume samples for both known and missing source clocks`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val enabled = MutableStateFlow(LocationSamplingState(true, elapsed))
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Double>()
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                uploaded += it.latitude
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock), elapsedRealtime = { elapsed }, samplingEnabled = enabled).run()
        }
        runCurrent()
        val sourceBeforePause = elapsed
        enabled.value = enabled.value.copy(enabled = false)
        runCurrent()
        advanceBy(30_000L)
        enabled.value = LocationSamplingState(true, elapsed)
        runCurrent()

        // Receipt is after resume and the source is within the 60-second age limit, but predates it.
        samples.send(sample(31.0).copy(sourceElapsedRealtime = sourceBeforePause))
        runCurrent()
        assertTrue(uploaded.isEmpty())
        samples.send(sample(31.05).let { it.copy(sourceElapsedRealtime = 0, locationTime = it.receivedAt - 5_000) })
        runCurrent()
        assertTrue("An unknown source must not bypass the resume boundary", uploaded.isEmpty())
        samples.send(sample(31.1).copy(sourceElapsedRealtime = elapsed))
        runCurrent()
        assertEquals(listOf(31.1), uploaded)

        advanceBy(30_000L)
        samples.send(sample(31.2).copy(sourceElapsedRealtime = 0L))
        runCurrent()
        assertEquals(listOf(31.1, 31.2), uploaded)
        job.cancel()
    }

    @Test
    fun `first resumed SDK point is accepted even when uploader observes readiness slightly later`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val enabled = MutableStateFlow(LocationSamplingState(true, elapsed))
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Double>()
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                uploaded += it.latitude
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock), elapsedRealtime = { elapsed }, samplingEnabled = enabled).run()
        }
        samples.send(sample(31.0))
        runCurrent()
        enabled.value = enabled.value.copy(enabled = false)
        runCurrent()
        advanceBy(30_000L)
        enabled.value = LocationSamplingState(true, elapsed)
        samples.send(sample(31.1).copy(sourceElapsedRealtime = elapsed))
        // The callback is genuinely post-resume; merely observing the transition takes one more ms.
        elapsed++
        now++
        runCurrent()
        assertEquals(listOf(31.0, 31.1), uploaded)
        job.cancel()
    }

    @Test
    fun `new sampling epoch invalidates old work even when StateFlow conflates pause and resume`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val enabled = MutableStateFlow(LocationSamplingState(true, elapsed))
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Double>()
        val results = mutableListOf<ApiResult<Unit>>()
        var firstCancelled = false
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                uploaded += it.latitude
                if (uploaded.size == 1) {
                    try { awaitCancellation() } finally { firstCancelled = true }
                }
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock), onUploadResult = { results += it },
                elapsedRealtime = { elapsed }, samplingEnabled = enabled).run()
        }
        samples.send(sample(31.0))
        runCurrent()
        samples.send(sample(31.1))
        runCurrent()
        enabled.value = enabled.value.copy(enabled = false)
        elapsed += 30_000L
        now += 30_000L
        enabled.value = LocationSamplingState(true, elapsed)
        samples.send(sample(31.2))
        runCurrent()
        assertTrue(firstCancelled)
        assertEquals(listOf(31.0, 31.2), uploaded)
        assertEquals(1, results.size)
        job.cancel()
    }

    @Test
    fun `business gate pauses and resumes the same SDK subscription without replaying a point`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Double>()
        val job = backgroundScope.launch {
            executor(gate, samples) { uploaded += it.latitude; ApiResult.Success(Unit) }.run()
        }
        samples.send(sample(31.0))
        runCurrent()
        samples.send(sample(31.1))
        runCurrent()
        gate.setEnabled(false)
        runCurrent()
        advanceBy(30_000L)
        gate.setEnabled(true)
        runCurrent()
        assertEquals(listOf(31.0), uploaded)
        samples.send(sample(31.2))
        runCurrent()
        assertEquals(listOf(31.0, 31.2), uploaded)
        job.cancel()
    }

    @Test
    fun `conflated business pause and resume cancels HTTP and clears its pending candidate`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Double>()
        val results = mutableListOf<ApiResult<Unit>>()
        var firstCancelled = false
        val job = backgroundScope.launch {
            executor(gate, samples, onResult = { results += it }) {
                uploaded += it.latitude
                if (uploaded.size == 1) {
                    try { awaitCancellation() } finally { firstCancelled = true }
                }
                ApiResult.Success(Unit)
            }.run()
        }
        samples.send(sample(31.0))
        runCurrent()
        samples.send(sample(31.1))
        runCurrent()

        // Neither the uploader nor its StateFlow subscriber observes the intermediate false value.
        gate.setEnabled(false)
        gate.setEnabled(true)
        runCurrent()
        assertTrue(firstCancelled)
        advanceBy(30_000L)
        assertEquals(listOf(31.0), uploaded)
        assertTrue(results.isEmpty())
        assertTrue(uploadErrors.isEmpty())

        samples.send(sample(31.2))
        runCurrent()
        assertEquals(listOf(31.0, 31.2), uploaded)
        assertEquals(1, results.size)
        job.cancel()
    }

    @Test
    fun `business resume rejects a point already buffered under the prior authorization`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val uploaded = mutableListOf<Double>()
        val locations = flow {
            // The conflated mailbox accepts this point before the producer changes authorization.
            // There is no suspension between that accepted send and the pause/resume transitions.
            emit(sample(31.0))
            gate.setEnabled(false)
            gate.setEnabled(true)
            emitAll(samples.receiveAsFlow())
        }
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, locations, {
                uploaded += it.latitude
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock),
                samplingEnabled = MutableStateFlow(LocationSamplingState(true)),
                elapsedRealtime = { elapsed }).run()
        }
        runCurrent()
        assertTrue(uploaded.isEmpty())

        samples.send(sample(31.1))
        runCurrent()
        assertEquals(listOf(31.1), uploaded)
        job.cancel()
    }

    @Test
    fun `paused noncancellable adapter must finish before another HTTP dispatch and cannot publish a late result`() = runTest {
        val gate = LocationReportingSession(1, "owner", account).apply { setEnabled(true) }
        val enabled = MutableStateFlow(LocationSamplingState(true, elapsed))
        val samples = Channel<LocationResult>(Channel.UNLIMITED)
        val finishFirst = CompletableDeferred<Unit>()
        var attempts = 0
        val results = mutableListOf<ApiResult<Unit>>()
        val job = backgroundScope.launch {
            ServiceLocationSession(gate, samples.receiveAsFlow(), {
                if (++attempts == 1) withContext(NonCancellable) { finishFirst.await() }
                ApiResult.Success(Unit)
            }, LocationSampleEvaluator(0, clock), onUploadResult = { results += it },
                elapsedRealtime = { elapsed }, samplingEnabled = enabled).run()
        }
        samples.send(sample())
        runCurrent()
        enabled.value = enabled.value.copy(enabled = false)
        runCurrent()
        advanceBy(30_000L)
        enabled.value = LocationSamplingState(true, elapsed)
        runCurrent()
        samples.send(sample())
        runCurrent()
        assertEquals(1, attempts)
        finishFirst.complete(Unit)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, results.size)
        job.cancel()
    }

    private fun executor(
        gate: LocationReportingSession,
        samples: Channel<LocationResult>,
        onResult: (ApiResult<Unit>) -> Unit = {},
        upload: suspend (LocationResult) -> ApiResult<Unit>,
    ) = ServiceLocationSession(gate, samples.receiveAsFlow(), upload,
        LocationSampleEvaluator(0, clock), samplingEnabled = MutableStateFlow(LocationSamplingState(true)),
        onUploadResult = onResult, elapsedRealtime = { elapsed })

    private var now = 100_000L
    private var elapsed = 1_000L
    private val clock = mockk<LocationClock> {
        every { currentTimeMillis() } answers { now }
        every { elapsedRealtime() } answers { elapsed }
    }

    private fun TestScope.advanceBy(millis: Long) {
        now += millis
        elapsed += millis
        advanceTimeBy(millis)
        runCurrent()
    }

    private fun sample(latitude: Double = 31.23): LocationResult {
        now++
        elapsed++
        return LocationResult(
            latitude = latitude, longitude = 121.47, provider = "amap_continuous",
            accuracy = 8f, coordType = "GCJ02", locationType = 5, trustedLevel = 1,
            locationTime = now, receivedAt = now, receivedElapsedRealtime = elapsed,
        )
    }
}
