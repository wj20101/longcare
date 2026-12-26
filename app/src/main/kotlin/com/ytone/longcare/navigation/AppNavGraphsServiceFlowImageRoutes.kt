package com.ytone.longcare.navigation

import com.ytone.longcare.features.photoupload.api.PhotoUploadActions
import com.ytone.longcare.features.photoupload.ui.PhotoUploadScreen
import com.ytone.longcare.features.servicecountdown.api.ServiceCountdownActions
import com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownScreen

internal fun AppEntryProviderBuilder.registerPhotoUploadRoute(navController: AppNavigator) {
    destination<PhotoUploadRoute> { backStackEntry ->
        val navController = navController.forEntry(backStackEntry.id, androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle)
        val route = backStackEntry.route<PhotoUploadRoute>()
        PhotoUploadScreen(
            actions = PhotoUploadActions(
                onNavigateBack = { navController.popBackStack() },
                onNavigateToCamera = { watermarkData, target ->
                    navController.navigateToCamera(watermarkData, target)
                },
            ),
            orderKey = route.orderParams.toOrderKey()
        )
    }
}

internal fun AppEntryProviderBuilder.registerServiceCountdownRoute(navController: AppNavigator) {
    destination<ServiceCountdownRoute> { backStackEntry ->
        val navController = navController.forEntry(backStackEntry.id, androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle)
        val route = backStackEntry.route<ServiceCountdownRoute>()
        ServiceCountdownScreen(
            actions = ServiceCountdownActions(
                onNavigateHomeAndClearStack = { navController.navigateToHomeAndClearStack() },
                onNavigateToEndServiceSelection = { orderKey, endType, projectIdList, owner ->
                    navController.navigateToEndServiceSelection(orderKey, endType, projectIdList, owner)
                },
                onNavigateToPhotoUpload = { orderKey ->
                    navController.navigateToPhotoUpload(orderKey)
                },
            ),
            orderKey = route.orderParams.toOrderKey(),
            projectIdList = route.projectIdList
        )
    }
}
