package com.ytone.longcare.features.photoupload.api

import com.ytone.longcare.model.WatermarkData
import com.ytone.longcare.model.OrderPhotoTarget

data class PhotoUploadActions(
    val onNavigateBack: () -> Unit,
    val onNavigateToCamera: (WatermarkData, OrderPhotoTarget) -> Unit,
)
