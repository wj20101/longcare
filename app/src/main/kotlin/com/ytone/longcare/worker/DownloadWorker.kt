package com.ytone.longcare.worker

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.ytone.longcare.common.diagnostics.DiagnosticCategory
import com.ytone.longcare.common.diagnostics.DiagnosticEventTracker
import com.ytone.longcare.R
import com.ytone.longcare.core.ui.R as CoreUiR
import com.ytone.longcare.core.common.di.IoDispatcher
import com.ytone.longcare.platform.update.apkDownloadUrl
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.ResponseBody
import okio.Buffer
import okio.buffer
import okio.sink
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Streaming
import retrofit2.http.Url
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val retrofit: Retrofit,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : CoroutineWorker(context, workerParams) {

    interface DownloadApi {
        @Streaming
        @GET
        suspend fun downloadFile(@Url url: String): Response<ResponseBody>
    }

    private val downloadApi: DownloadApi by lazy {
        retrofit.create(DownloadApi::class.java)
    }

    override suspend fun doWork(): Result {
        val rawUrl =
            inputData.getString(KEY_URL)
                ?: return Result.failure(
                    workDataOf(KEY_ERROR to applicationContext.getString(R.string.update_invalid_url))
                )
        val url = apkDownloadUrl(rawUrl)
            ?: return Result.failure(
                workDataOf(KEY_ERROR to applicationContext.getString(R.string.update_https_required)),
            )
        val versionCode = inputData.getInt(KEY_VERSION_CODE, 0)
        val fileName = if (versionCode > 0) "longcare_${versionCode}.apk" else {
            // Previously enqueued workers supplied only a filename.
            inputData.getString(KEY_FILE_NAME)?.let(::sanitizeApkFileName) ?: return Result.failure(
                workDataOf(KEY_ERROR to applicationContext.getString(R.string.update_file_name_required))
            )
        }

        return withContext(ioDispatcher) {
            try {
                setProgress(workDataOf(KEY_PROGRESS to 0))

                val downloadDir = applicationContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: File(applicationContext.cacheDir, "apk_install")
                if (!downloadDir.exists()) {
                    downloadDir.mkdirs()
                }

                val file = File(downloadDir, fileName)
                // WorkManager can prune a successful request before the user installs the APK.
                val sizes = if (versionCode > 0) {
                    applicationContext.getSharedPreferences("completed_apk_sizes", Context.MODE_PRIVATE)
                } else null
                val size = sizes?.getLong(fileName, 0L) ?: 0L
                if (size > 0L && file.isFile && file.length() == size) return@withContext completed(file, size)
                downloadWithRetrofit(url, file, sizes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                DiagnosticEventTracker.trackError(
                    category = UPDATE_DIAGNOSTIC_CATEGORY,
                    event = "apk_download_io_exception",
                    description = "APK下载网络IO异常",
                    throwable = e,
                    extras = DiagnosticEventTracker.safeUrlExtras(url) + mapOf(
                        "fileName" to fileName,
                    ),
                )
                return@withContext if (runAttemptCount < MAX_RETRY_COUNT) {
                    Result.retry()
                } else {
                    Result.failure(
                        workDataOf(
                            KEY_ERROR to applicationContext.getString(
                                CoreUiR.string.common_network_error_retry,
                            ),
                        ),
                    )
                }
            } catch (e: Exception) {
                DiagnosticEventTracker.trackError(
                    category = UPDATE_DIAGNOSTIC_CATEGORY,
                    event = "apk_download_exception",
                    description = "APK下载过程异常",
                    throwable = e,
                    extras = DiagnosticEventTracker.safeUrlExtras(url) + mapOf(
                        "fileName" to fileName,
                    ),
                )
                return@withContext Result.failure(
                    workDataOf(
                        KEY_ERROR to applicationContext.getString(R.string.update_download_failed),
                    )
                )
            }
        }
    }

    private suspend fun downloadWithRetrofit(
        url: String,
        finalFile: File,
        completedSizes: SharedPreferences?,
    ): Result {
        val fileName = finalFile.name
        val response = downloadApi.downloadFile(url)
        if (!response.isSuccessful) {
            DiagnosticEventTracker.trackError(
                category = UPDATE_DIAGNOSTIC_CATEGORY,
                event = "apk_download_http_failure",
                description = "APK下载HTTP状态失败",
                extras = DiagnosticEventTracker.safeUrlExtras(url) + mapOf(
                    "fileName" to fileName,
                    "httpCode" to response.code(),
                    "httpMessage" to response.message(),
                ),
            )
            return Result.failure(
                workDataOf(KEY_ERROR to applicationContext.getString(R.string.update_download_failed))
            )
        }

        val rangeLength = if (response.code() == HttpURLConnection.HTTP_PARTIAL) {
            completeRangeLength(response.headers()["Content-Range"])
        } else null
        if (response.code() == HttpURLConnection.HTTP_PARTIAL && rangeLength == null) {
            response.body()?.close()
            return Result.failure(
                workDataOf(KEY_ERROR to applicationContext.getString(R.string.update_download_incomplete)),
            )
        }

        val responseBody = response.body() ?: run {
            DiagnosticEventTracker.trackError(
                category = UPDATE_DIAGNOSTIC_CATEGORY,
                event = "apk_download_empty_body",
                description = "APK下载响应体为空",
                extras = DiagnosticEventTracker.safeUrlExtras(url) + mapOf(
                    "fileName" to fileName,
                    "httpCode" to response.code(),
                ),
            )
            return Result.failure(
                workDataOf(KEY_ERROR to applicationContext.getString(R.string.update_empty_response)),
            )
        }

        val temporaryFile = File(finalFile.parentFile, ".$fileName.$id.part")
        temporaryFile.delete()
        val contentLength = responseBody.contentLength()
        val buffer = Buffer()
        var bytesRead = 0L
        var lastProgress = -1
        var lastUpdateTime = 0L
        val updateInterval = 500L // 500ms 更新间隔

        try {
            responseBody.source().use { input ->
                temporaryFile.sink().buffer().use { output ->
                    var read: Long
                    while (input.read(buffer, 8192).also { read = it } != -1L) {
                        currentCoroutineContext().ensureActive()
                        output.write(buffer, read)
                        bytesRead += read

                        if (contentLength > 0) {
                            val progress = (bytesRead * 100 / contentLength).coerceAtMost(99L).toInt()
                            val currentTime = System.currentTimeMillis()

                            if (
                                progress != lastProgress &&
                                (progress - lastProgress >= 1 || currentTime - lastUpdateTime >= updateInterval)
                            ) {
                                setProgress(workDataOf(KEY_PROGRESS to progress))
                                lastProgress = progress
                                lastUpdateTime = currentTime
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (bytesRead == 0L) {
                return Result.failure(
                    workDataOf(KEY_ERROR to applicationContext.getString(R.string.update_empty_response)),
                )
            }

            if ((contentLength >= 0L && bytesRead != contentLength) ||
                (rangeLength != null && bytesRead != rangeLength) || temporaryFile.length() != bytesRead
            ) {
                return Result.failure(
                    workDataOf(
                        KEY_ERROR to applicationContext.getString(R.string.update_download_incomplete),
                    ),
                )
            }

            currentCoroutineContext().ensureActive()
            publishDownloadedApk(temporaryFile, finalFile)
            completedSizes?.edit { putLong(fileName, bytesRead) }

            setProgress(workDataOf(KEY_PROGRESS to 100))

            return completed(finalFile, bytesRead)
        } finally {
            if (temporaryFile.exists()) temporaryFile.delete()
        }
    }

    private fun completed(file: File, size: Long) = Result.success(workDataOf(
        KEY_FILE_PATH to file.absolutePath, KEY_FILE_NAME to file.name, KEY_FILE_SIZE to size,
    ))

    companion object {
        const val KEY_VERSION_CODE = "versionCode"
        const val KEY_URL = "url"
        const val KEY_FILE_NAME = "fileName"
        const val KEY_FILE_PATH = "filePath"
        const val KEY_PROGRESS = "progress"
        const val KEY_ERROR = "error"
        const val KEY_FILE_SIZE = "fileSize"
        private val UPDATE_DIAGNOSTIC_CATEGORY = DiagnosticCategory.APP_UPDATE
        private const val MAX_RETRY_COUNT = 2
    }
}

private fun publishDownloadedApk(temporaryFile: File, finalFile: File) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        moveAtomicallyOnApi26(temporaryFile, finalFile)
        return
    }

    if (!temporaryFile.renameTo(finalFile)) {
        throw IOException("无法发布下载完成的安装包")
    }
}

private val fullByteRange = Regex("""bytes\s+0+-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

private fun completeRangeLength(header: String?): Long? {
    val range = fullByteRange.matchEntire(header?.trim() ?: return null) ?: return null
    val lastByte = range.groupValues[1].toLongOrNull() ?: return null
    return range.groupValues[2].toLongOrNull()?.takeIf { it > 0 && lastByte == it - 1 }
}

@RequiresApi(Build.VERSION_CODES.O)
private fun moveAtomicallyOnApi26(temporaryFile: File, finalFile: File) {
    try {
        Files.move(
            temporaryFile.toPath(),
            finalFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(
            temporaryFile.toPath(),
            finalFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
    }
}

internal fun sanitizeApkFileName(rawFileName: String): String {
    val leafName = File(rawFileName).name
    val sanitized = leafName
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .trimStart('.')
        .take(MAX_APK_FILE_NAME_LENGTH)
        .ifBlank { "longcare-update.apk" }
    return if (sanitized.endsWith(".apk", ignoreCase = true)) sanitized else "$sanitized.apk"
}

private const val MAX_APK_FILE_NAME_LENGTH = 120
