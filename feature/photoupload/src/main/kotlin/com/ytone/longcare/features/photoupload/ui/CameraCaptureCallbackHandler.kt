package com.ytone.longcare.features.photoupload.ui

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import com.ytone.longcare.domain.repository.OrderPhotoOutput
import android.content.Context
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.LifecycleCameraController
import androidx.core.content.ContextCompat
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.features.photoupload.vm.CameraViewModel
import com.ytone.longcare.features.photoupload.vm.CaptureStamp
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

internal suspend fun LifecycleCameraController.saveLocatedImage(
    context: Context,
    file: File,
    viewModel: CameraViewModel,
    prepareWatermark: () -> Boolean,
    onDispatched: () -> Unit,
    output: OrderPhotoOutput? = null,
    onLocationFailure: (LocationFailure) -> Unit,
): CaptureStamp? {
    val options = ImageCapture.OutputFileOptions.Builder(file).build()
    val executor = ContextCompat.getMainExecutor(context)
    val prepared = viewModel.shutterStamp(prepareWatermark, onLocationFailure) ?: return null
    var dispatched = false
    try {
        // Room may suspend. Recheck freshness and session at the actual CameraX dispatch boundary.
        val stamp = if (output == null) prepared else {
            output.markShutter()
            currentCoroutineContext().ensureActive()
            viewModel.checkedStamp(prepared.location) ?: run {
                onLocationFailure(LocationFailure.QUALITY)
                return null
            }
        }
        suspendCancellableCoroutine<Unit> { continuation ->
            val callback = object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    if (continuation.isActive) continuation.resume(Unit) else if (output == null) file.delete()
                }

                override fun onError(exception: ImageCaptureException) {
                    if (continuation.isActive) continuation.resumeWithException(exception) else if (output == null) file.delete()
                }
            }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            viewModel.ensureCameraSession()
            takePicture(options, executor, callback)
            dispatched = true
            onDispatched()
        }
        return stamp
    } finally {
        if (!dispatched && output != null) {
            withContext(NonCancellable) { output.cancelUnfiredShutter() }
        }
    }
}
