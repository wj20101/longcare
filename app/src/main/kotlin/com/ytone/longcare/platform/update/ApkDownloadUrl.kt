package com.ytone.longcare.platform.update

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun apkDownloadUrl(value: String?): String? =
    value?.trim()?.toHttpUrlOrNull()?.takeIf { it.isHttps }?.toString()
