package com.ytone.longcare.features.photoupload.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.ytone.longcare.domain.repository.*
import com.ytone.longcare.model.*
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhotoProcessingViewModelTest {
    private val main = StandardTestDispatcher()
    private val order = OrderKey(42, 7)
    private val sessions = mockk<UserSessionRepository>()
    private val details = mockk<OrderDetailRepository>()
    private val images = mockk<OrderImageRepository>()
    private val photos = mockk<OrderPhotoStore>()
    private val state = MutableStateFlow(UserSessionSnapshot(9, User(userId = 1, companyId = 2, userName = "护理员")))
    private val rows = MutableStateFlow(emptyList<OrderImageEntity>())
    private val store = ViewModelStore()
    private lateinit var vm: PhotoProcessingViewModel

    @Before fun setup() {
        Dispatchers.setMain(main)
        every { sessions.sessionSnapshot } returns state
        every { images.observeImagesByOrderId(order) } returns rows
        coEvery { images.getImagesByOrderId(order) } coAnswers { rows.value }
        vm = PhotoProcessingViewModel(sessions, details, images, photos, mockk(relaxed = true), mockk(relaxed = true), SavedStateHandle())
        store.put("photos", vm)
        vm.setOrderKey(order)
    }
    @After fun finish() { store.clear(); Dispatchers.resetMain() }

    private fun row(id: Long, uploaded: Boolean = false) = OrderImageEntity(id = id, orderId = 42,
        imageType = ImageType.BEFORE_CARE.value, localUri = "file:///photo-$id.jpg",
        uploadStatus = if (uploaded) ImageUploadStatus.SUCCESS.value else ImageUploadStatus.PENDING.value,
        cloudKey = if (uploaded) "key-$id" else null)

    @Test fun snapshotWaitsForRoomAndIncludesPhotoAdmittedDuringUpload() = runTest(main) {
        rows.value = listOf(row(1, uploaded = true), row(2))
        val upload = CompletableDeferred<Unit>()
        coEvery { photos.upload(any()) } coAnswers {
            val entry = firstArg<OrderImageEntity>()
            if (entry.id == 2L) upload.await()
            rows.value = rows.value.map { if (it.id == entry.id) row(it.id, true) else it }
            "key-${entry.id}"
        }
        val first = async { vm.uploadSuccessfulImagesToCloud() }
        val repeat = async { vm.uploadSuccessfulImagesToCloud() }
        runCurrent()
        assertFalse(first.isCompleted)
        rows.value += row(3)
        upload.complete(Unit)
        first.await().getOrThrow()
        repeat.await().getOrThrow()
        assertEquals(listOf("key-1","key-2","key-3"), rows.value.map { it.cloudKey })
        coVerify(exactly = 2) { photos.upload(any()) }
    }

    @Test fun returnBeforeRoomQueryCompletesWaitsForCommittedRows() = runTest(main) {
        val loading = CompletableDeferred<List<OrderImageEntity>>()
        coEvery { images.getImagesByOrderId(order) } coAnswers { loading.await() }
        val result = async { vm.uploadSuccessfulImagesToCloud() }
        runCurrent()
        assertFalse(result.isCompleted)
        loading.complete(listOf(row(5,true)))
        result.await().getOrThrow()
        coVerify(exactly = 0) { photos.upload(any()) }
    }

    @Test fun failedOrEmptyReadAndFailedLocalPhotoNeverPublish() = runTest(main) {
        coEvery { images.getImagesByOrderId(order) } throws IllegalStateException("db")
        assertTrue(vm.uploadSuccessfulImagesToCloud().isFailure)
        coEvery { images.getImagesByOrderId(order) } returns emptyList()
        assertTrue(vm.uploadSuccessfulImagesToCloud().isFailure)
        coEvery { images.getImagesByOrderId(order) } returns listOf(row(1,true), row(2).copy(uploadStatus=ImageUploadStatus.FAILED.value))
        assertTrue(vm.uploadSuccessfulImagesToCloud().isFailure)
        coVerify(exactly=0) { photos.upload(any()) }
    }

    @Test fun accountChangeDuringCloudUploadCannotReturnPreviousOrderKeys() = runTest(main) {
        rows.value = listOf(row(2))
        coEvery { photos.upload(any()) } coAnswers {
            state.value = UserSessionSnapshot(10, User(userId = 8))
            rows.value = listOf(row(2,true))
            "key-2"
        }
        assertTrue(runCatching { vm.uploadSuccessfulImagesToCloud() }.exceptionOrNull() is CancellationException)
    }

    @Test fun captureDestinationAndWatermarkUseTheSelectedPlanAndActor() = runTest(main) {
        every { details.getCachedOrderInfo(order) } returns ServiceOrderInfoModel(userInfo = UserInfoM(name="测试姓名",address="测试地址"))
        val (text,target) = requireNotNull(vm.cameraRequest(ImageTaskType.CENTER_CARE, order))
        assertEquals("测试姓名", text.insuredPerson)
        assertEquals("测试地址", text.address)
        assertEquals("护理员", text.caregiver)
        assertEquals(ImageType.CENTER_CARE, target.type)
        assertEquals(order, target.order)
        assertEquals("2:0:1", target.owner)
    }
}
