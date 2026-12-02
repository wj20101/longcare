package com.ytone.longcare.features.update.viewmodel

import android.app.Application
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.lifecycle.SavedStateHandle
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.ytone.longcare.R
import com.ytone.longcare.common.diagnostics.DiagnosticEventTracker
import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.model.AppVersionModel
import com.ytone.longcare.util.MainDispatcherRule
import com.ytone.longcare.worker.DownloadWorker
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
class AppUpdateViewModelTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())
    @get:Rule val files = TemporaryFolder()
    private val workManager = mockk<WorkManager>(relaxed = true)
    private val textResolver = mockk<ResourceTextResolver>(relaxed = true)
    private val offer = AppVersionModel(versionCode = 82, versionName = "1.0.7", downUrl = "https://example.test/apk")
    private val apk by lazy { files.newFile("longcare_82.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) } }
    private val path get() = apk.absolutePath
    private val saved = SavedStateHandle()

    private val workId = UUID.randomUUID()
    private val named = MutableStateFlow(emptyList<WorkInfo>())
    private val byId = MutableStateFlow<WorkInfo?>(null)
    private val operation = mockk<Operation>()

    @Before fun setUp() {
        every { operation.result } returns CallbackToFutureAdapter.getFuture { it.set(Operation.SUCCESS); "enqueue" }
        every { workManager.getWorkInfosForUniqueWorkFlow("apk-update-82") } returns named
        every { workManager.getWorkInfoByIdFlow(workId) } returns byId
        every { workManager.enqueueUniqueWork("apk-update-82", ExistingWorkPolicy.KEEP, any<OneTimeWorkRequest>()) } answers {
            // Simulate KEEP returning a winning request with an ID different from the proposed one.
            publish(WorkInfo.State.ENQUEUED)
            operation
        }
    }

    @After fun tearDown() { unmockkObject(DiagnosticEventTracker) }

    @Test fun `independent tasks share the actual download and reuse the completed file`() = runTest {
        val model = model()
        model.requestUpdate(offer)
        model.requestUpdate(offer)
        runCurrent()
        assertTrue(model.uiState.value.isDownloading)
        val reopened = AppUpdateViewModel(workManager, SavedStateHandle(), textResolver)
        reopened.onDialogPresented(82)
        reopened.requestUpdate(offer)
        runCurrent()
        assertTrue(reopened.uiState.value.isDownloading)
        verify(atLeast = 2) { workManager.getWorkInfoByIdFlow(workId) }
        publish(WorkInfo.State.SUCCEEDED)
        runCurrent()
        assertEquals(path, reopened.takeInstallRequest(82))
        assertFalse(model.uiState.value.isDownloading)
        assertTrue(model.uiState.value.installRequested)

        val fresh = AppUpdateViewModel(workManager, SavedStateHandle(), textResolver)
        fresh.onDialogPresented(82)
        runCurrent()
        assertEquals(path, fresh.uiState.value.downloadedApk)
        assertNull(fresh.takeInstallRequest(82))
        fresh.requestUpdate(offer)
        assertEquals(path, fresh.takeInstallRequest(82))

        val resumed = model() // The app was in the background when the download finished.
        resumed.onDialogPresented(82)
        assertNull(resumed.takeInstallRequest(81))
        assertEquals(path, resumed.takeInstallRequest(82))
        assertNull(resumed.takeInstallRequest(82))
        val afterInstaller = model()
        afterInstaller.onDialogPresented(82)
        assertNull(afterInstaller.takeInstallRequest(82))
        afterInstaller.requestUpdate(offer)
        assertEquals(path, afterInstaller.takeInstallRequest(82))
        verify(exactly = 1) { workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) }
    }

    @Test fun `a different version or unversioned legacy result cannot install the previous apk`() = runTest {
        for (previous in listOf(81, null)) {
            saved["app_update.version_code"] = previous
            saved["app_update.pending_install_path"] = path
            saved["app_update.install_requested"] = true
            val model = model()
            model.onDialogPresented(82)
            assertNull(model.takeInstallRequest(82))
            assertNull(model.uiState.value.downloadedApk)
        }
    }

    @Test fun `restoring a queued download keeps it busy until completion without another enqueue`() = runTest {
        val id = UUID.randomUUID()
        saved["app_update.version_code"] = 82
        saved["app_update.current_work_id"] = id.toString()
        val work = MutableStateFlow<WorkInfo?>(workInfo(WorkInfo.State.BLOCKED, id))
        every { workManager.getWorkInfoByIdFlow(id) } returns work
        val model = model()
        model.onDialogPresented(82)
        model.requestUpdate(offer)
        runCurrent()
        assertTrue(model.uiState.value.isDownloading)
        work.value = workInfo(WorkInfo.State.SUCCEEDED)
        runCurrent()
        assertEquals(path, model.takeInstallRequest(82))
        verify(exactly = 0) { workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) }
    }

    @Test fun `a pruned or cancelled download can be requested again`() = runTest {
        val id = UUID.randomUUID()
        saved["app_update.version_code"] = 82
        saved["app_update.current_work_id"] = id.toString()
        every { workManager.getWorkInfoByIdFlow(id) } returns MutableStateFlow(null)
        val model = model()
        model.onDialogPresented(82)
        runCurrent()
        assertFalse(model.uiState.value.isDownloading)
        assertNull(saved.get<String>("app_update.current_work_id"))
        assertNull(model.takeInstallRequest(82))
    }

    @Test fun `a removed or truncated download is discarded before the installer can open it`() {
        mockkObject(DiagnosticEventTracker)
        every { DiagnosticEventTracker.currentUserId() } returns "test"
        every { DiagnosticEventTracker.trackError(any(), any(), any(), any(), any(), any()) } returns Unit
        for (missing in listOf(false, true)) {
            saved["app_update.version_code"] = 82
            saved["app_update.pending_install_path"] = path
            saved["app_update.file_size"] = 3L
            saved["app_update.install_requested"] = true
            if (missing) apk.delete() else apk.writeBytes(byteArrayOf(1))
            val model = model()
            model.onDialogPresented(82)
            assertNull(model.takeInstallRequest(82))
            assertNull(model.uiState.value.downloadedApk)
            assertNull(saved.get<String>("app_update.pending_install_path"))
            val message = if (missing) R.string.update_apk_missing else R.string.update_download_incomplete
            verify { textResolver.text(message) }
        }
    }

    @Test fun `a truncated completed result or a failed request allows a new download`() = runTest {
        for (state in listOf(WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED, WorkInfo.State.CANCELLED)) {
            publish(state)
            if (state == WorkInfo.State.SUCCEEDED) {
                // Make WorkInfo's recorded size independent of the current file length.
                val recorded = workDataOf(DownloadWorker.KEY_FILE_PATH to path, DownloadWorker.KEY_FILE_SIZE to 20L)
                every { named.value.single().outputData } returns recorded
            }
            val fresh = AppUpdateViewModel(workManager, SavedStateHandle(), textResolver)
            fresh.requestUpdate(offer)
            runCurrent()
            assertTrue(fresh.uiState.value.isDownloading)
        }
        verify(exactly = 3) { workManager.enqueueUniqueWork("apk-update-82", ExistingWorkPolicy.KEEP, any<OneTimeWorkRequest>()) }
    }

    @Test fun `cancel on a reopened task targets the actual running work`() = runTest {
        publish(WorkInfo.State.ENQUEUED)
        val reopened = model()
        reopened.onDialogPresented(82)
        runCurrent()
        reopened.cancelDownload()
        verify { workManager.cancelWorkById(workId) }
        assertFalse(reopened.uiState.value.isDownloading)
    }

    private fun model() = AppUpdateViewModel(workManager, saved, textResolver)

    private fun publish(state: WorkInfo.State) {
        val info = workInfo(state)
        named.value = listOf(info)
        byId.value = info
    }

    private fun workInfo(state: WorkInfo.State, id: UUID = workId): WorkInfo = mockk {
        every { this@mockk.id } returns id
        every { this@mockk.state } returns state
        every { outputData } returns workDataOf(
            DownloadWorker.KEY_FILE_PATH to path, DownloadWorker.KEY_FILE_SIZE to apk.length(),
        )
    }
}
