package com.ytone.longcare.features.photoupload.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.domain.repository.OrderPhotoStore
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.domain.system.ServicePhotoConfigProvider
import com.ytone.longcare.model.ImageTask
import com.ytone.longcare.model.ImageTaskStatus
import com.ytone.longcare.model.ImageTaskType
import com.ytone.longcare.model.ImageType
import com.ytone.longcare.model.ImageUploadStatus
import com.ytone.longcare.model.OrderCameraRequest
import com.ytone.longcare.model.OrderImageEntity
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.OrderPhotoTarget
import com.ytone.longcare.model.WatermarkData
import com.ytone.longcare.model.photoOwner
import com.ytone.longcare.model.result.ApiResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

@HiltViewModel
class PhotoProcessingViewModel @Inject constructor(
    private val sessions: UserSessionRepository,
    private val orders: OrderDetailRepository,
    private val images: OrderImageRepository,
    private val photos: OrderPhotoStore,
    config: ServicePhotoConfigProvider,
    textResolver: ResourceTextResolver,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val messages = textResolver.photoUploadMessages()
    private val _imageTasks = MutableStateFlow<List<ImageTask>>(emptyList())
    val imageTasks = _imageTasks.asStateFlow()
    private val _isUploading = MutableStateFlow(false)
    val isUploading = _isUploading.asStateFlow()
    val currentTaskType = savedState.getStateFlow<ImageTaskType?>("captureTaskType", null)
    private val _photoLimit = MutableStateFlow(ServicePhotoLimitState())
    val photoLimitState = _photoLimit.asStateFlow()
    private val errors = Channel<String>(Channel.BUFFERED)
    val events = errors.receiveAsFlow()
    private val confirm = Mutex()
    private var order: OrderKey? = null
    private var observation: Job? = null

    init {
        viewModelScope.launch {
            val max = try {
                config.getMaxServicePhotoCount()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                0
            }
            _photoLimit.value = ServicePhotoLimitState(true, ServicePhotoLimitPolicy.normalize(max))
        }
    }

    fun setOrderKey(orderKey: OrderKey) {
        if (order == orderKey && observation?.isActive == true) return
        observation?.cancel()
        order = orderKey
        _imageTasks.value = emptyList()
        observation = viewModelScope.launch {
            images.observeImagesByOrderId(orderKey)
                .catch { errors.send(messages.imageProcessingFailed) }
                .collect { rows -> _imageTasks.value = rows.mapNotNull { it.toTask() } }
        }
    }

    fun setCurrentTaskType(type: ImageTaskType, retakeId: String? = null) {
        savedState["captureTaskType"] = type
        savedState["retakeCaptureId"] = retakeId
    }

    fun canAddPhoto(type: ImageTaskType): Boolean = photoLimitState.value.let {
        it.isLoaded && ServicePhotoLimitPolicy.canAdd(imageTasks.value.count { photo ->
            photo.taskType == type && photo.retakeCaptureId == null
        }, it.maxPhotosPerCategory)
    }

    suspend fun cameraRequest(type: ImageTaskType, order: OrderKey): OrderCameraRequest? {
        val session = sessions.sessionSnapshot.value
        val user = session.user ?: return null
        val detail = orders.getCachedOrderInfo(order) ?: (orders.getOrderInfo(order) as? ApiResult.Success)?.data ?: return null
        if (session.generation != sessions.sessionSnapshot.value.generation) return null
        val (title, imageType) = when (type) {
            ImageTaskType.BEFORE_CARE -> messages.beforeService to ImageType.BEFORE_CARE
            ImageTaskType.CENTER_CARE -> messages.duringService to ImageType.CENTER_CARE
            ImageTaskType.AFTER_CARE -> messages.afterService to ImageType.AFTER_CARE
        }
        val watermark = WatermarkData(title, detail.userInfo?.name ?: messages.unknownElder, user.userName,
            detail.userInfo?.address.orEmpty())
        val target = OrderPhotoTarget(order, imageType, user.photoOwner())
        val retakeId = savedState.get<String>("retakeCaptureId")
        return OrderCameraRequest(watermark, if (retakeId == null) target else target.copy(captureId = retakeId))
    }

    fun removeTask(id: String) = editPhoto { images.deleteImage(requireNotNull(order), id.toLong()) }

    fun retryTask(id: String) = editPhoto {
        val row = images.getImagesByOrderId(requireNotNull(order)).first { it.id.toString() == id }
        photos.upload(row)
    }

    private fun editPhoto(action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errors.send(messages.imageProcessingFailed)
            }
        }
    }

    suspend fun uploadSuccessfulImagesToCloud(): Result<Unit> = confirm.withLock {
        _isUploading.value = true
        try {
            val key = requireNotNull(order)
            val session = sessions.sessionSnapshot.value
            check(session.user != null)
            suspend fun snapshot(): List<OrderImageEntity> {
                val rows = images.getImagesByOrderId(key)
                if (order != key || sessions.sessionSnapshot.value.generation != session.generation) {
                    throw CancellationException("Photo order or account changed")
                }
                check(rows.isNotEmpty() && rows.none { it.localFailure() }) { messages.imageProcessingFailed }
                return rows
            }
            var rows = snapshot()
            while (rows.any { !it.uploaded() }) {
                rows.filterNot { it.uploaded() }.forEach { photos.upload(it) }
                rows = snapshot()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            _isUploading.value = false
        }
    }
}

private fun OrderImageEntity.uploaded() = uploadStatus == ImageUploadStatus.SUCCESS.value && !cloudKey.isNullOrBlank()

private fun OrderImageEntity.localFailure() = needsRetake || uploadStatus == ImageUploadStatus.FAILED.value ||
    uploadStatus == ImageUploadStatus.CANCELLED.value

private fun OrderImageEntity.toTask(): ImageTask? {
    val type = when (getImageTypeEnum()) {
        ImageType.CUSTOMER, ImageType.BEFORE_CARE -> ImageTaskType.BEFORE_CARE
        ImageType.CENTER_CARE -> ImageTaskType.CENTER_CARE
        ImageType.AFTER_CARE -> ImageTaskType.AFTER_CARE
        ImageType.ELDER_VERIFICATION -> return null
    }
    return ImageTask(id.toString(), localUri, type, resultUri = localUri,
        status = if (localFailure()) ImageTaskStatus.FAILED else ImageTaskStatus.SUCCESS,
        errorMessage = errorMessage, isUploaded = uploaded(), key = cloudKey, cloudUrl = cloudUrl,
        retakeCaptureId = captureId.takeIf { needsRetake })
}
