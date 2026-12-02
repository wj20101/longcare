package com.ytone.longcare.features.update.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ytone.longcare.common.utils.ApkInstallUtils
import com.ytone.longcare.model.AppVersionModel
import com.ytone.longcare.features.update.viewmodel.AppUpdateViewModel

@Composable
fun AppUpdateDialog(
    appVersionModel: AppVersionModel,
    viewModel: AppUpdateViewModel,
    onDismiss: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current

    LaunchedEffect(viewModel, appVersionModel.versionCode, lifecycleOwner, context) {
        viewModel.onDialogPresented(appVersionModel.versionCode)
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.uiState.collect { state ->
                if (state.installRequested) {
                    val path = viewModel.takeInstallRequest(appVersionModel.versionCode) ?: return@collect
                    ApkInstallUtils.installApk(context, path)?.let { viewModel.onInstallFailed(path, it) }
                }
            }
        }
    }

    AppUpdateDialogContent(
        appVersionModel = appVersionModel,
        isDownloading = uiState.isDownloading,
        readyToInstall = uiState.downloadedApk != null,
        downloadProgress = uiState.downloadProgress,
        errorMessage = uiState.error,
        onDismiss = onDismiss,
        onUpdate = { viewModel.requestUpdate(appVersionModel) },
        onCancelDownload = viewModel::cancelDownload,
    )
}
