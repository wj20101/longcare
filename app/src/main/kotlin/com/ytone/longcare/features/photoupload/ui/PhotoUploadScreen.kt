package com.ytone.longcare.features.photoupload.ui

import com.ytone.longcare.common.utils.CustomBackHandler
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ytone.longcare.R
import com.ytone.longcare.features.photoupload.api.PhotoUploadActions
import com.ytone.longcare.model.ImageTask
import com.ytone.longcare.model.ImageTaskStatus
import com.ytone.longcare.model.ImageTaskType
import com.ytone.longcare.theme.bgGradientBrush
import com.ytone.longcare.ui.screen.TagCategory
import com.ytone.longcare.features.photoupload.viewmodel.PhotoProcessingViewModel
import com.ytone.longcare.shared.vm.SharedOrderDetailViewModel
import com.ytone.longcare.model.OrderKey
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import com.ytone.longcare.common.utils.PermissionPurposeDialog
import com.ytone.longcare.common.utils.UnifiedPermissionHelper
import com.ytone.longcare.common.utils.cameraPermissionPurposeNotice

// --- 数据模型 ---
enum class PhotoCategory(@param:StringRes val titleRes: Int, val tagCategory: TagCategory) {
    BEFORE_CARE(R.string.photo_upload_before_care, tagCategory = TagCategory.DEFAULT),
    CENTER_CARE(R.string.photo_upload_during_care, tagCategory = TagCategory.ORANGE),
    AFTER_CARE(R.string.photo_upload_after_care, tagCategory = TagCategory.BLUE)
}

// --- 主屏幕入口 ---
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoUploadScreen(
    actions: PhotoUploadActions,
    orderKey: OrderKey,
    viewModel: PhotoProcessingViewModel = hiltViewModel(),
    sharedViewModel: SharedOrderDetailViewModel = hiltViewModel()
) {
    // 统一处理系统返回键，与导航按钮行为一致（返回上一页）
    CustomBackHandler(customAction = actions.onNavigateBack)

    // 收集ViewModel状态
    val imageTasks by viewModel.imageTasks.collectAsStateWithLifecycle()
    val isUploading by viewModel.isUploading.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val currentTaskType by viewModel.currentTaskType.collectAsStateWithLifecycle()
    val photoLimitState by viewModel.photoLimitState.collectAsStateWithLifecycle()
    var showCameraPurposeNotice by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val showMessage: (String) -> Unit = { message ->
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    LaunchedEffect(viewModel, sharedViewModel, orderKey) {
        viewModel.setOrderKey(orderKey)
        sharedViewModel.getOrderInfo(orderKey)
    }
    LaunchedEffect(viewModel) { viewModel.events.collect { showMessage(it) } }

    fun openCameraForTask(taskType: ImageTaskType) {
        scope.launch {
            val data = viewModel.cameraRequest(taskType, orderKey)
            if (data != null && viewModel.currentTaskType.value == taskType) {
                actions.onNavigateToCamera(data.watermark, data.target)
            } else if (data == null) {
                showMessage(resources.getString(com.ytone.longcare.core.ui.R.string.order_detail_load_failed))
            }
        }
    }

    val cameraResultLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { isGranted ->
            if (isGranted) {
                currentTaskType?.let { taskType ->
                    openCameraForTask(taskType)
                }
            } else {
                showMessage(resources.getString(R.string.camera_permission_required))
            }
        }
    )

    fun requestCameraForTask(taskType: ImageTaskType, retakeId: String? = null) {
        when {
            !photoLimitState.isLoaded -> {
                showMessage(resources.getString(R.string.photo_upload_config_loading))
            }
            retakeId == null && !viewModel.canAddPhoto(taskType) -> {
                photoLimitState.maxPhotosPerCategory?.let { maxCount ->
                    showMessage(resources.getString(R.string.photo_upload_limit_reached, maxCount))
                }
            }
            else -> {
                viewModel.setCurrentTaskType(taskType, retakeId)
                if (UnifiedPermissionHelper.isCameraPermissionGranted(context)) {
                    openCameraForTask(taskType)
                } else {
                    showCameraPurposeNotice = true
                }
            }
        }
    }

    // 根据任务类型获取不同分类的任务
    val beforeCareTasks = imageTasks.filter { it.taskType == ImageTaskType.BEFORE_CARE }
    val centerCareTasks = imageTasks.filter { it.taskType == ImageTaskType.CENTER_CARE }
    val afterCareTasks = imageTasks.filter { it.taskType == ImageTaskType.AFTER_CARE }

    // 检查三个分类是否都有成功上传的图片
    val hasBeforeCareSuccess = beforeCareTasks.any { it.status == ImageTaskStatus.SUCCESS }
    val hasCenterCareSuccess = centerCareTasks.any { it.status == ImageTaskStatus.SUCCESS }
    val hasAfterCareSuccess = afterCareTasks.any { it.status == ImageTaskStatus.SUCCESS }
    val hasCategoriesHaveImages = hasBeforeCareSuccess || hasCenterCareSuccess || hasAfterCareSuccess

    Box(modifier = Modifier.fillMaxSize().background(bgGradientBrush)) {
        Scaffold(
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = { PhotoUploadTopBar(actions = actions) },
            containerColor = Color.Transparent,
            bottomBar = {
            PhotoUploadBottomActionBar(
                buttonText = if (isUploading) {
                    stringResource(R.string.photo_upload_uploading)
                } else {
                    stringResource(R.string.photo_upload_confirm_and_next)
                },
                isUploading = isUploading,
                enabled = hasCategoriesHaveImages && !isUploading,
                viewModel = viewModel,
                actions = actions,
                scope = scope,
                onShowMessage = showMessage,
            )
            }
        ) { paddingValues ->
            PhotoUploadScreenContent(
                paddingValues = paddingValues,
                beforeCareTasks = beforeCareTasks,
                centerCareTasks = centerCareTasks,
                afterCareTasks = afterCareTasks,
                isUploading = isUploading,
                isPhotoLimitLoaded = photoLimitState.isLoaded,
                maxPhotosPerCategory = photoLimitState.maxPhotosPerCategory,
                onAddBeforeCarePhoto = {
                    requestCameraForTask(ImageTaskType.BEFORE_CARE)
                },
                onAddCenterCarePhoto = {
                    requestCameraForTask(ImageTaskType.CENTER_CARE)
                },
                onAddAfterCarePhoto = {
                    requestCameraForTask(ImageTaskType.AFTER_CARE)
                },
                onRetryTask = { id ->
                    val task = imageTasks.firstOrNull { it.id == id }
                    if (task?.retakeCaptureId != null) requestCameraForTask(task.taskType, task.retakeCaptureId)
                    else viewModel.retryTask(id)
                },
                onRemoveTask = viewModel::removeTask
            )
        }
    }

    if (showCameraPurposeNotice) {
        PermissionPurposeDialog(
            notice = cameraPermissionPurposeNotice(stringResource(R.string.photo_upload_camera_purpose)),
            onConfirm = {
                showCameraPurposeNotice = false
                cameraResultLauncher.launch(Manifest.permission.CAMERA)
            },
            onDismiss = { showCameraPurposeNotice = false }
        )
    }
}
