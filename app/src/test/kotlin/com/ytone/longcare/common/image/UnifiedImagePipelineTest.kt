package com.ytone.longcare.common.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnifiedImagePipelineTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `jpeg encoder rejects output larger than the configured limit`() {
        val bitmap = solidBitmap(width = 64, height = 64, color = Color.BLUE)
        val restrictivePolicy =
            ImageProcessingPolicy(
                targetShortEdgePx = null,
                initialJpegQuality = 90,
                minimumJpegQuality = 90,
                jpegQualityStep = 5,
                maxOutputBytes = 16,
            )

        val error =
            runCatching {
                UnifiedJpegEncoder.encode(bitmap = bitmap, policy = restrictivePolicy)
            }.exceptionOrNull()

        assertThat(error).isInstanceOf(IOException::class.java)
        bitmap.recycle()
    }

    @Test
    fun `managed bitmap output is non-empty bounded and deletable`() =
        runTest {
            val pipeline =
                UnifiedImagePipeline(
                    context = context,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val bitmap = solidBitmap(width = 640, height = 480, color = Color.GREEN)

            val output =
                pipeline.saveBitmap(
                    bitmap = bitmap,
                    purpose = ManagedImagePurpose.MANUAL_FACE_CAPTURE,
                    filePrefix = "pipeline_test",
                )

            assertThat(output.exists()).isTrue()
            assertThat(output.length()).isGreaterThan(0L)
            assertThat(output.length())
                .isAtMost(ImageProcessingPolicies.FACE_PHOTO.maxOutputBytes)
            assertThat(output.parentFile?.name).isEqualTo("face_captures")
            assertThat(pipeline.deleteManagedImage(Uri.fromFile(output))).isTrue()
            assertThat(output.exists()).isFalse()
            bitmap.recycle()
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `watermarked capture applies EXIF orientation compression and cleanup`() =
        runTest {
            val pipeline =
                UnifiedImagePipeline(
                    context = context,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val sourceBitmap = solidBitmap(width = 1200, height = 800, color = Color.WHITE)
            val temporaryFile = File(context.cacheDir, "pipeline_source_${System.nanoTime()}.jpg")
            FileOutputStream(temporaryFile).use { output ->
                assertThat(sourceBitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)).isTrue()
            }
            ExifInterface(temporaryFile.absolutePath).apply {
                setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_ROTATE_90.toString(),
                )
                saveAttributes()
            }
            val watermark = solidBitmap(width = 120, height = 60, color = Color.RED)

            val output =
                pipeline.processWatermarkedCapture(
                    WatermarkedCaptureRequest(
                        temporaryCaptureFile = temporaryFile,
                        watermarkBitmap = watermark,
                        watermarkStartPx = 20f,
                        watermarkBottomPx = 20f,
                    )
                )
            val decoded = BitmapFactory.decodeFile(output.absolutePath)

            assertThat(decoded.width).isEqualTo(800)
            assertThat(decoded.height).isEqualTo(1200)
            assertThat(output.length())
                .isAtMost(ImageProcessingPolicies.WATERMARKED_PHOTO.maxOutputBytes)
            assertThat(temporaryFile.exists()).isFalse()
            assertThat(watermark.isRecycled).isTrue()
            val watermarkPixel = decoded.getPixel(70, decoded.height - 50)
            assertThat(Color.red(watermarkPixel)).isGreaterThan(Color.green(watermarkPixel))
            assertThat(Color.red(watermarkPixel)).isGreaterThan(Color.blue(watermarkPixel))

            decoded.recycle()
            sourceBitmap.recycle()
            pipeline.deleteManagedImage(Uri.fromFile(output))
        }

    @Test
    fun `watermarked capture failure still releases temporary artifacts`() =
        runTest {
            val pipeline =
                UnifiedImagePipeline(
                    context = context,
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val invalidCapture =
                File(context.cacheDir, "failed_capture_${System.nanoTime()}.jpg")
            val source = solidBitmap(width = 200, height = 200, color = Color.WHITE)
            FileOutputStream(invalidCapture).use { output ->
                assertThat(source.compress(Bitmap.CompressFormat.JPEG, 95, output)).isTrue()
            }
            val watermark = solidBitmap(width = 120, height = 60, color = Color.RED)
            val impossibleOutputPolicy =
                ImageProcessingPolicy(
                    targetShortEdgePx = null,
                    initialJpegQuality = 90,
                    minimumJpegQuality = 90,
                    jpegQualityStep = 5,
                    maxOutputBytes = 1,
                )

            val failure =
                runCatching {
                    pipeline.processWatermarkedCapture(
                        request =
                            WatermarkedCaptureRequest(
                                temporaryCaptureFile = invalidCapture,
                                watermarkBitmap = watermark,
                                watermarkStartPx = 0f,
                                watermarkBottomPx = 0f,
                            ),
                        policy = impossibleOutputPolicy,
                    )
                }.exceptionOrNull()

            assertThat(failure).isInstanceOf(IOException::class.java)
            assertThat(invalidCapture.exists()).isFalse()
            assertThat(watermark.isRecycled).isTrue()
            source.recycle()
        }

    @Test
    fun `oversized watermark fits within small photo with both corners visible`() = runTest {
        val pipeline = UnifiedImagePipeline(context, StandardTestDispatcher(testScheduler))
        val source = solidBitmap(160, 120, Color.WHITE)
        val temporary = File.createTempFile("small-capture-", ".jpg", context.cacheDir)
        temporary.outputStream().use { source.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        source.recycle()
        val stamp = solidBitmap(240, 160, Color.RED)
        Canvas(stamp).drawRect(192f, 112f, 240f, 160f, Paint().apply { color = Color.BLUE })
        val photo = pipeline.processWatermarkedCapture(WatermarkedCaptureRequest(temporary, stamp, 20f, 10f))
        val jpeg = BitmapFactory.decodeFile(photo.absolutePath)
        val first = jpeg.getPixel(25, 35)
        val last = jpeg.getPixel(133, 103)
        assertThat(Color.red(first)).isGreaterThan(220)
        assertThat(Color.blue(first)).isLessThan(40)
        assertThat(Color.blue(last)).isGreaterThan(220)
        assertThat(Color.red(last)).isLessThan(40)
        assertThat(Color.green(jpeg.getPixel(153, 115))).isGreaterThan(220)
        jpeg.recycle()
        pipeline.deleteManagedImage(Uri.fromFile(photo))
    }

    @Test
    fun `pause after JPEG commit but before caller resumes cleans up the undelivered photo`() {
        val caller = QueuedDispatcher()
        val worker = QueuedDispatcher()
        val scope = CoroutineScope(caller)
        val pipeline = UnifiedImagePipeline(context, worker)
        val before = pipeline.listManagedImages(ManagedImagePurpose.WATERMARKED_PHOTO).toSet()
        val input = File.createTempFile("cancelled-capture-", ".jpg", context.cacheDir)
        val source = solidBitmap(320, 240, Color.WHITE)
        input.outputStream().use { source.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        source.recycle()
        val stamp = solidBitmap(40, 30, Color.BLUE)
        var received: File? = null
        val capture = scope.launch {
            received = pipeline.processWatermarkedCapture(WatermarkedCaptureRequest(input, stamp, 0f, 0f))
        }
        try {
            caller.drain()
            worker.drain()
            val committed = pipeline.listManagedImages(ManagedImagePurpose.WATERMARKED_PHOTO).toSet() - before
            assertThat(committed).hasSize(1)
            capture.cancel()
            caller.drain()
            worker.drain()
            caller.drain()
            assertThat(capture.isCancelled && capture.isCompleted).isTrue()
            assertThat(received).isNull()
            assertThat(File(committed.single()).exists()).isFalse()
            assertThat(input.exists()).isFalse()
            assertThat(stamp.isRecycled).isTrue()
        } finally {
            scope.cancel()
            (pipeline.listManagedImages(ManagedImagePurpose.WATERMARKED_PHOTO).toSet() - before)
                .forEach { File(it).delete() }
        }
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private fun solidBitmap(
        width: Int,
        height: Int,
        color: Int,
    ): Bitmap =
        createBitmap(width, height).apply { eraseColor(color) }
}
