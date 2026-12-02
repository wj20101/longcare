package com.ytone.longcare.common.utils

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import com.ytone.longcare.R
import java.io.File

object ApkInstallUtils {
    /** Called by the visible update dialog. Android handles source approval and package installation. */
    @StringRes
    fun installApk(context: Context, filePath: String): Int? {
        val file = File(filePath)
        if (!file.isFile || file.length() == 0L) return R.string.update_apk_missing
        return try {
            val uri = FileProviderHelper.getUriForFile(context, file)
            context.startActivity(buildInstallIntent(uri, file.name))
            null
        } catch (_: ActivityNotFoundException) {
            R.string.update_no_apk_handler
        } catch (e: Exception) {
            logE("启动系统安装器失败", tag = "ApkInstallUtils", throwable = e)
            R.string.update_open_apk_failed
        }
    }

    internal fun buildInstallIntent(uri: Uri, fileName: String): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        clipData = ClipData.newRawUri(fileName, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
