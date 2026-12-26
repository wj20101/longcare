package com.ytone.longcare.features.photoupload.viewmodel

data class ServicePhotoLimitState(
    val isLoaded: Boolean = false,
    val maxPhotosPerCategory: Int? = null,
)

internal object ServicePhotoLimitPolicy {
    fun normalize(configuredMax: Int): Int? = configuredMax.takeIf { it > 0 }

    fun canAdd(currentCount: Int, maxCount: Int?): Boolean =
        maxCount == null || currentCount < maxCount
}
