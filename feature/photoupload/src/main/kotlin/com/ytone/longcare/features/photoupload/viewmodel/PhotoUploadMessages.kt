package com.ytone.longcare.features.photoupload.viewmodel

import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.feature.photoupload.R

internal data class PhotoUploadMessages(
    val beforeService: String,
    val duringService: String,
    val afterService: String,
    val unknownElder: String,
    val imageProcessingFailed: String,
)

internal fun ResourceTextResolver.photoUploadMessages(): PhotoUploadMessages = PhotoUploadMessages(
    beforeService = text(R.string.photo_watermark_before_service),
    duringService = text(R.string.photo_watermark_during_service),
    afterService = text(R.string.photo_watermark_after_service),
    unknownElder = text(R.string.photo_watermark_unknown_elder),
    imageProcessingFailed = text(R.string.photo_image_processing_failed),
)
