package com.ytone.longcare.features.update.viewmodel

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.ytone.longcare.R
import com.ytone.longcare.common.diagnostics.DiagnosticCategory
import com.ytone.longcare.common.diagnostics.DiagnosticEventTracker
import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.model.AppVersionModel
import com.ytone.longcare.worker.DownloadWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@HiltViewModel
class AppUpdateViewModel @Inject constructor(
    private val workManager: WorkManager,
    private val savedStateHandle: SavedStateHandle,
    private val textResolver: ResourceTextResolver,
) : ViewModel() {
    private val _uiState = MutableStateFlow(AppUpdateUiState())
    val uiState = _uiState.asStateFlow()
    private var observation: Job? = null
    private var presentedVersion: Int? = null
    private var currentWorkId: UUID?
        get() = savedStateHandle.get<String>(KEY_WORK_ID)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        set(value) { savedStateHandle[KEY_WORK_ID] = value?.toString() }

    fun onDialogPresented(versionCode: Int) {
        if (presentedVersion == versionCode) return
        observation?.cancel()
        if (savedStateHandle.get<Int>(KEY_VERSION) != versionCode) {
            if (currentWorkId != null || _uiState.value.isDownloading) cancelDownload()
            savedStateHandle[KEY_VERSION] = versionCode
            savedStateHandle.remove<String>(KEY_APK_PATH)
            savedStateHandle.remove<Long>(KEY_APK_SIZE)
            savedStateHandle.remove<Boolean>(KEY_INSTALL_REQUESTED)
        }
        presentedVersion = versionCode
        val path = savedStateHandle.get<String>(KEY_APK_PATH)
        _uiState.value = AppUpdateUiState(
            isDownloading = currentWorkId != null,
            downloadedApk = path,
            installRequested = path != null && savedStateHandle.get<Boolean>(KEY_INSTALL_REQUESTED) == true,
        )
        if (path == null) findDownload(versionCode)
    }

    fun requestUpdate(version: AppVersionModel) {
        onDialogPresented(version.versionCode)
        if (_uiState.value.isDownloading) return
        if (_uiState.value.downloadedApk != null) {
            requestInstallation()
            return
        }
        _uiState.value = AppUpdateUiState(isDownloading = true)
        findDownload(version.versionCode, version)
    }

    private fun findDownload(versionCode: Int, requested: AppVersionModel? = null) {
        observation?.cancel()
        observation = viewModelScope.launch {
            try {
                val name = workName(versionCode)
                val namedWork = workManager.getWorkInfosForUniqueWorkFlow(name)
                val savedId = currentWorkId
                // A saved task may predate uniquely named downloads.
                val existing = namedWork.first().singleOrNull()
                    ?: savedId?.let { workManager.getWorkInfoByIdFlow(it).first() }
                if (existing?.state == WorkInfo.State.SUCCEEDED &&
                    useCompletedDownload(existing, install = requested != null || existing.id == savedId)
                ) return@launch

                val work = when {
                    existing != null && !existing.state.isFinished -> existing
                    requested != null -> {
                        workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, downloadRequest(requested)).await()
                        // KEEP may have accepted another caller's request. Always observe the stored UUID.
                        namedWork.first().singleOrNull()
                    }
                    else -> null
                }
                if (work == null) {
                    if (savedId != null && existing?.state == WorkInfo.State.FAILED) {
                        downloadFailed(existing.outputData.getString(DownloadWorker.KEY_ERROR))
                    } else {
                        currentWorkId = null
                        _uiState.value = AppUpdateUiState()
                    }
                } else {
                    observeDownload(work.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                downloadFailed(cause = e)
            }
        }
    }

    private fun downloadRequest(version: AppVersionModel) =
        OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(
                DownloadWorker.KEY_URL to version.downUrl,
                DownloadWorker.KEY_VERSION_CODE to version.versionCode,
            ))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

    private suspend fun observeDownload(id: UUID) {
        currentWorkId = id
        _uiState.value = AppUpdateUiState(isDownloading = true)
        workManager.getWorkInfoByIdFlow(id).first { info ->
            when (info?.state) {
                WorkInfo.State.RUNNING -> _uiState.value = _uiState.value.copy(
                    downloadProgress = info.progress.getInt(DownloadWorker.KEY_PROGRESS, 0),
                )
                WorkInfo.State.SUCCEEDED -> if (!useCompletedDownload(info, install = true)) {
                    downloadFailed(textResolver.text(R.string.update_download_incomplete))
                }
                WorkInfo.State.FAILED -> downloadFailed(info.outputData.getString(DownloadWorker.KEY_ERROR))
                WorkInfo.State.CANCELLED, null -> {
                    currentWorkId = null
                    _uiState.value = AppUpdateUiState()
                }
                else -> Unit
            }
            info == null || info.state.isFinished
        }
    }

    private fun useCompletedDownload(info: WorkInfo, install: Boolean): Boolean {
        val path = info.outputData.getString(DownloadWorker.KEY_FILE_PATH) ?: return false
        val size = info.outputData.getLong(DownloadWorker.KEY_FILE_SIZE, 0L)
        if (fileError(path, size) != null) return false

        savedStateHandle[KEY_APK_PATH] = path
        savedStateHandle[KEY_APK_SIZE] = size
        currentWorkId = null
        _uiState.value = AppUpdateUiState(downloadedApk = path, downloadProgress = 100)
        if (install) requestInstallation()
        return true
    }

    private fun downloadFailed(reason: String? = null, cause: Exception? = null) {
        val id = currentWorkId
        currentWorkId = null
        _uiState.value = AppUpdateUiState(error = reason ?: textResolver.text(R.string.update_download_failed))
        DiagnosticEventTracker.trackError(
            category = DiagnosticCategory.APP_UPDATE,
            event = "apk_download_worker_failed",
            description = "APK下载任务失败",
            throwable = cause,
            extras = mapOf("workId" to id?.toString(), "error" to reason),
        )
    }

    fun cancelDownload() {
        observation?.cancel()
        val id = currentWorkId
        if (id != null) workManager.cancelWorkById(id)
        else presentedVersion?.let { workManager.cancelUniqueWork(workName(it)) }
        currentWorkId = null
        _uiState.value = AppUpdateUiState()
    }

    private fun requestInstallation() {
        savedStateHandle[KEY_INSTALL_REQUESTED] = true
        _uiState.value = _uiState.value.copy(installRequested = true, error = null)
    }

    /** Take an install request once from the resumed dialog. Keep the file for an explicit retry. */
    fun takeInstallRequest(versionCode: Int): String? {
        val state = _uiState.value
        if (versionCode != presentedVersion || !state.installRequested) return null
        savedStateHandle[KEY_INSTALL_REQUESTED] = false
        _uiState.value = state.copy(installRequested = false)
        val path = state.downloadedApk ?: return null
        fileError(path, savedStateHandle[KEY_APK_SIZE])?.let { error ->
            onInstallFailed(path, error)
            return null
        }
        return path
    }

    @StringRes
    private fun fileError(path: String, size: Long?): Int? {
        val file = File(path)
        return when {
            !file.isFile -> R.string.update_apk_missing
            size == null || size <= 0L || file.length() != size -> R.string.update_download_incomplete
            else -> null
        }
    }

    fun onInstallFailed(filePath: String, @StringRes message: Int) {
        if (_uiState.value.downloadedApk != filePath) return
        val path = filePath.takeUnless { message == R.string.update_apk_missing || message == R.string.update_download_incomplete }
        if (path == null) {
            savedStateHandle.remove<String>(KEY_APK_PATH)
            savedStateHandle.remove<Long>(KEY_APK_SIZE)
        }
        _uiState.value = _uiState.value.copy(downloadedApk = path, error = textResolver.text(message))
        DiagnosticEventTracker.trackError(
            category = DiagnosticCategory.APP_UPDATE,
            event = "apk_install_launch_failed",
            description = "无法打开系统安装器",
            extras = mapOf("versionCode" to presentedVersion, "error" to _uiState.value.error),
        )
    }

    private companion object {
        fun workName(versionCode: Int) = "apk-update-$versionCode"

        const val KEY_VERSION = "app_update.version_code"
        const val KEY_WORK_ID = "app_update.current_work_id"
        const val KEY_APK_PATH = "app_update.pending_install_path"
        const val KEY_APK_SIZE = "app_update.file_size"
        const val KEY_INSTALL_REQUESTED = "app_update.install_requested"
    }
}

data class AppUpdateUiState(
    val isDownloading: Boolean = false,
    val downloadProgress: Int = 0,
    val downloadedApk: String? = null,
    val installRequested: Boolean = false,
    val error: String? = null,
)
