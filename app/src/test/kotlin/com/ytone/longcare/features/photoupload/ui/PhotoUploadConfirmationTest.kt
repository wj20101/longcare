package com.ytone.longcare.features.photoupload.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.ytone.longcare.R
import com.ytone.longcare.features.photoupload.api.PhotoUploadActions
import com.ytone.longcare.features.photoupload.viewmodel.PhotoProcessingViewModel
import com.ytone.longcare.features.photoupload.viewmodel.ServicePhotoLimitState
import com.ytone.longcare.model.ImageTask
import com.ytone.longcare.model.ImageTaskStatus
import com.ytone.longcare.model.ImageTaskType
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.theme.LongCareTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoUploadConfirmationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun confirmationUsesOnlyRoomPhotosPublishedToThePage() {
        val order = OrderKey(42, 7)
        val rows = MutableStateFlow(emptyList<ImageTask>())
        val vm = mockk<PhotoProcessingViewModel>(relaxed = true)
        every { vm.imageTasks } returns rows
        every { vm.isUploading } returns MutableStateFlow(false)
        every { vm.currentTaskType } returns MutableStateFlow(ImageTaskType.CENTER_CARE)
        every { vm.photoLimitState } returns MutableStateFlow(ServicePhotoLimitState(isLoaded = true, maxPhotosPerCategory = 3))
        every { vm.events } returns emptyFlow()
        val actions = PhotoUploadActions({}, { _, _ -> })
        val detail = mockk<com.ytone.longcare.shared.vm.SharedOrderDetailViewModel>(relaxed = true)
        compose.setContent {
            LongCareTheme { PhotoUploadScreen(actions, order, vm, detail) }
        }

        val button = compose.onNodeWithText(compose.activity.getString(R.string.photo_upload_confirm_and_next))
        button.assertIsNotEnabled()
        compose.runOnIdle {
            rows.value = listOf(ImageTask("9", "file:///managed/new.jpg", ImageTaskType.CENTER_CARE,
                status = ImageTaskStatus.SUCCESS))
        }
        button.assertIsEnabled()
    }
}
