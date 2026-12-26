package com.ytone.longcare.features.servicecountdown.api

import com.ytone.longcare.model.OrderKey

data class ServiceCountdownActions(
    val onNavigateHomeAndClearStack: () -> Unit,
    val onNavigateToEndServiceSelection: (OrderKey, Int, List<Int>, String) -> Unit,
    val onNavigateToPhotoUpload: (OrderKey) -> Unit,
)
