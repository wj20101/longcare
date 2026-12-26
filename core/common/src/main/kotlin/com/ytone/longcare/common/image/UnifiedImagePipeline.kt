package com.ytone.longcare.common.image

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Environment
import androidx.exifinterface.media.ExifInterface
import com.ytone.longcare.core.common.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

fun orderCameraInputs(context: Context, output: File): File {
    val previous = File(context.cacheDir, "order_camera/${output.nameWithoutExtension}")
    return if (previous.isDirectory) previous else File(output.parentFile, ".${output.name}.inputs")
}

private const val LEGACY_FACE_CAPTURE_DIRECTORY = "face_capture"

data class WatermarkedCaptureRequest(
    val temporaryCaptureFile: File,
    val watermarkBitmap: Bitmap,
    val watermarkStartPx: Float,
    val watermarkBottomPx: Float,
    val reservedOutput: File? = null,
    val recordEncoding: (suspend (Long, String) -> Unit)? = null,
)

/**
 * App-wide image output boundary: decode/orient, watermark, compress, persist and delete.
 */
@Singleton
class UnifiedImagePipeline @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun processWatermarkedCapture(
        request: WatermarkedCaptureRequest,
        policy: ImageProcessingPolicy = ImageProcessingPolicies.WATERMARKED_PHOTO,
    ): File {
        // IO can finish writing before cancellation discards the result on the caller's dispatcher.
        var destination: File? = null
        try {
            return withContext(ioDispatcher) {
                withTimeout(processingTimeoutMillis()) {
                    val target = request.reservedOutput ?: createOutputFile(ManagedImagePurpose.WATERMARKED_PHOTO, "captured_image")
                    destination = target
                    processWatermarkedCaptureOnWorker(request, policy, target)
                }.also { request.releaseInputs() }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable + ioDispatcher) {
                if (request.reservedOutput == null) destination?.delete()
                request.releaseInputs()
            }
            throw failure
        }
    }

    private fun WatermarkedCaptureRequest.releaseInputs() {
        watermarkBitmap.recycleSafely()
        if (reservedOutput == null) temporaryCaptureFile.delete()
    }

    suspend fun saveBitmap(
        bitmap: Bitmap,
        purpose: ManagedImagePurpose,
        filePrefix: String,
        policy: ImageProcessingPolicy = ImageProcessingPolicies.FACE_PHOTO,
    ): File =
        withContext(ioDispatcher) {
            val target = createOutputFile(purpose = purpose, filePrefix = filePrefix)
            writeJpegAtomically(bitmap = bitmap, target = target, policy = policy)
        }

    suspend fun deleteManagedImage(uri: Uri): Boolean =
        withContext(ioDispatcher) {
            runCatching {
                val file = uri.toManagedFileOrNull() ?: return@runCatching false
                file.exists() && file.delete()
            }.getOrDefault(false)
        }

    /** True when there is no managed file left to delete, including historical content URIs. */
    suspend fun releaseManagedImage(uri: Uri): Boolean = withContext(ioDispatcher) {
        try {
            val file = uri.toManagedFileOrNull() ?: return@withContext true
            !file.exists() || file.delete()
        } catch (_: IOException) {
            false
        }
    }

    suspend fun deleteManagedImages(uris: Iterable<Uri>) {
        withContext(ioDispatcher) {
            uris.forEach { uri ->
                runCatching {
                    val file = uri.toManagedFileOrNull()
                    if (file?.exists() == true) {
                        file.delete()
                    }
                }
            }
        }
    }

    fun listManagedImages(purpose: ManagedImagePurpose): List<String> =
        purposeDirectory(purpose)
            .listFiles { file -> file.isFile && file.extension.equals("jpg", ignoreCase = true) }
            ?.sortedByDescending(File::lastModified)
            ?.map(File::getAbsolutePath)
            .orEmpty()

    private suspend fun processWatermarkedCaptureOnWorker(
        request: WatermarkedCaptureRequest,
        policy: ImageProcessingPolicy,
        target: File,
    ): File {
        var decodedBitmap: Bitmap? = null
        var orientedBitmap: Bitmap? = null
        var outputBitmap: Bitmap? = null

        try {
            currentCoroutineContext().ensureActive()
            decodedBitmap = decodeSampled(request.temporaryCaptureFile, policy)
            orientedBitmap = applyExifOrientation(decodedBitmap, request.temporaryCaptureFile)
            if (orientedBitmap !== decodedBitmap) {
                decodedBitmap.recycleSafely()
                decodedBitmap = null
            }

            currentCoroutineContext().ensureActive()
            outputBitmap =
                addWatermark(
                    // CameraController includes the front camera's mirroring in the saved EXIF.
                    source = requireNotNull(orientedBitmap),
                    watermark = request.watermarkBitmap,
                    startPx = request.watermarkStartPx,
                    bottomPx = request.watermarkBottomPx,
                )
            orientedBitmap.recycleSafely()
            orientedBitmap = null

            currentCoroutineContext().ensureActive()
            return writeJpegAtomically(
                bitmap = requireNotNull(outputBitmap),
                target = target,
                policy = policy,
                recordEncoding = request.recordEncoding,
            )
        } finally {
            decodedBitmap.recycleSafely()
            orientedBitmap.recycleSafely()
            outputBitmap.recycleSafely()
        }
    }

    private fun decodeSampled(
        source: File,
        policy: ImageProcessingPolicy,
    ): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Captured image bounds could not be decoded.")
        }

        val sampleSize =
            policy.targetShortEdgePx?.let { target ->
                calculateSampleSize(bounds.outWidth, bounds.outHeight, target)
            } ?: 1
        val options =
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        return BitmapFactory.decodeFile(source.absolutePath, options)
            ?: throw IOException("Captured image could not be decoded.")
    }

    private fun applyExifOrientation(
        bitmap: Bitmap,
        source: File,
    ): Bitmap {
        val orientation =
            ExifInterface(source.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        return when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL ->
                transformBitmap(bitmap) { it.postScale(-1f, 1f) }

            ExifInterface.ORIENTATION_ROTATE_180 ->
                transformBitmap(bitmap) { it.postRotate(180f) }

            ExifInterface.ORIENTATION_FLIP_VERTICAL ->
                transformBitmap(bitmap) { it.postScale(1f, -1f) }

            ExifInterface.ORIENTATION_TRANSPOSE ->
                transformBitmap(bitmap) {
                    it.postRotate(90f)
                    it.postScale(-1f, 1f)
                }

            ExifInterface.ORIENTATION_ROTATE_90 ->
                transformBitmap(bitmap) { it.postRotate(90f) }

            ExifInterface.ORIENTATION_TRANSVERSE ->
                transformBitmap(bitmap) {
                    it.postRotate(270f)
                    it.postScale(-1f, 1f)
                }

            ExifInterface.ORIENTATION_ROTATE_270 ->
                transformBitmap(bitmap) { it.postRotate(270f) }

            else -> bitmap
        }
    }

    private fun transformBitmap(
        bitmap: Bitmap,
        configure: (Matrix) -> Unit,
    ): Bitmap {
        val matrix = Matrix().also(configure)
        return Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true,
        )
    }

    private fun addWatermark(
        source: Bitmap,
        watermark: Bitmap,
        startPx: Float,
        bottomPx: Float,
    ): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val left = startPx.coerceIn(0f, source.width / 4f)
        val bottom = bottomPx.coerceIn(0f, source.height / 4f)
        val scale = minOf(1f, (source.width - 2 * left) / watermark.width, (source.height - 2 * bottom) / watermark.height)
        val baseline = source.height - bottom
        val bounds = RectF(left, baseline - watermark.height * scale, left + watermark.width * scale, baseline)
        Canvas(output).apply {
            drawBitmap(source, null, Rect(0, 0, source.width, source.height), null)
            drawBitmap(watermark, null, bounds, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return output
    }

    private suspend fun writeJpegAtomically(
        bitmap: Bitmap,
        target: File,
        policy: ImageProcessingPolicy,
        recordEncoding: (suspend (Long, String) -> Unit)? = null,
    ): File {
        val encoded = UnifiedJpegEncoder.encode(bitmap = bitmap, policy = policy)
        val parent = target.parentFile ?: throw IOException("Image output directory is unavailable.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Image output directory could not be created.")
        }
        val temporary = if (recordEncoding == null) stagingFile(target) else {
            val hash = MessageDigest.getInstance("SHA-256").digest(encoded.bytes).toHex()
            recordEncoding(encoded.bytes.size.toLong(), hash)
            stagingFile(target, hash)
        }
        try {
            FileOutputStream(temporary).use { output ->
                output.write(encoded.bytes)
                output.fd.sync()
            }
            if (temporary.length() <= 0L) {
                throw IOException("Image output file is empty.")
            }
            check(temporary.length() <= policy.maxOutputBytes) { "Encoded image exceeds size limit" }
            if ((recordEncoding == null && target.exists()) || !temporary.renameTo(target)) {
                throw IOException("Could not publish a new complete image.")
            }
            return target
        } catch (error: Throwable) {
            if (recordEncoding == null) temporary.delete()
            throw error
        }
    }

    internal fun stagingFile(target: File) = File(target.parentFile, ".${target.name}.tmp")

    private fun stagingFile(target: File, hash: String) = File(target.parentFile, ".${target.name}.$hash.tmp")

    /** A pre-v7 final name was published by rename. An unverified staging file remains available for retake. */
    fun recoverWatermarkedFile(target: File, size: Long?, hash: String?): Boolean {
        if (hash == null || size == null) {
            if (!target.isFile || target.length() < 4) return false
            val complete = RandomAccessFile(target, "r").use {
                if (it.readUnsignedShort() != 0xffd8) return@use false
                it.seek(it.length() - 2)
                it.readUnsignedShort() == 0xffd9
            }
            if (!complete) return false
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(target.path, bounds)
            return bounds.outWidth > 0 && bounds.outHeight > 0
        }
        fun matches(file: File): Boolean {
            if (!file.isFile || file.length() != size) return false
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().toHex() == hash
        }
        if (matches(target)) return true
        val staged = stagingFile(target, hash)
        if (!matches(staged)) return false
        if (!staged.renameTo(target)) throw IOException("Could not publish verified JPEG")
        return true
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    fun hasCaptureEvidence(target: File): Boolean = target.exists() || stagingFile(target).exists() ||
        orderCameraInputs(context, target).listFiles()?.isNotEmpty() == true

    fun reservedWatermarkFile(captureId: String): File {
        val id = UUID.fromString(captureId)
        require(id.toString() == captureId)
        return File(orderPhotoDirectory(), "captured_${id}.jpg")
    }

    private fun orderPhotoDirectory() = File(context.filesDir, "order_watermarks")

    fun discardStagingFile(target: File) {
        stagingFile(target).delete()
        target.parentFile?.listFiles { _, name -> name.startsWith(".${target.name}.") && name.endsWith(".tmp") }
            ?.forEach { it.delete() }
        val inputs = orderCameraInputs(context, target)
        inputs.listFiles()?.forEach { it.delete() }
        inputs.delete()
    }

    private fun createOutputFile(
        purpose: ManagedImagePurpose,
        filePrefix: String,
    ): File {
        val directory = purposeDirectory(purpose)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Managed image directory could not be created.")
        }
        return File(
            directory,
            "${filePrefix}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg",
        )
    }

    private fun purposeDirectory(purpose: ManagedImagePurpose): File {
        val root =
            if (purpose.useExternalPicturesDirectory) {
                context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir
            } else {
                context.filesDir
            }
        return File(root, purpose.directoryName)
    }

    private fun Uri.toManagedFileOrNull(): File? {
        if (scheme != null && scheme != "file") return null
        val candidatePath = path ?: return null
        val candidate = File(candidatePath).canonicalFile
        val managedRoots =
            ManagedImagePurpose.entries.map { purposeDirectory(it).canonicalFile } + orderPhotoDirectory().canonicalFile +
                File(context.filesDir, LEGACY_FACE_CAPTURE_DIRECTORY).canonicalFile
        if (managedRoots.any { root -> candidate.isInside(root) }) {
            return candidate
        }

        // Support cleanup of images created before the unified subdirectory was introduced.
        val legacyPicturesRoot =
            (context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir)
                .canonicalFile
        return candidate.takeIf { file ->
            file.parentFile == legacyPicturesRoot && file.name.startsWith("captured_image_")
        }
    }

    private fun File.isInside(root: File): Boolean =
        path == root.path || path.startsWith(root.path + File.separator)

    private fun processingTimeoutMillis(): Long {
        val memoryClass =
            context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 128
        return when {
            memoryClass >= 256 -> 15_000L
            memoryClass >= 128 -> 25_000L
            else -> 35_000L
        }
    }

    private fun calculateSampleSize(
        width: Int,
        height: Int,
        targetShortEdgePx: Int,
    ): Int {
        var sampleSize = 1
        while (true) {
            val next = sampleSize * 2
            if (minOf(width / next, height / next) >= targetShortEdgePx) {
                sampleSize = next
            } else {
                return sampleSize
            }
        }
    }

    private fun Bitmap?.recycleSafely() {
        if (this != null && !isRecycled) recycle()
    }
}
