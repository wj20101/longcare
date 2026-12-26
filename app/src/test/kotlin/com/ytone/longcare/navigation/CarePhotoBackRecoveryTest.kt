package com.ytone.longcare.navigation

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation3.runtime.NavKey
import androidx.room.Room
import com.ytone.longcare.common.image.UnifiedImagePipeline
import com.ytone.longcare.common.image.WatermarkedCaptureRequest
import com.ytone.longcare.data.database.LongCareDatabase
import com.ytone.longcare.data.database.entity.OrderEntityDb
import com.ytone.longcare.data.repository.ImageRepository
import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.domain.system.ServicePhotoConfigProvider
import com.ytone.longcare.features.photoupload.api.PhotoUploadActions
import com.ytone.longcare.features.photoupload.ui.PhotoUploadScreen
import com.ytone.longcare.features.photoupload.viewmodel.PhotoProcessingViewModel
import com.ytone.longcare.model.*
import com.ytone.longcare.shared.vm.SharedOrderDetailViewModel
import com.ytone.longcare.theme.LongCareTheme
import io.mockk.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarePhotoBackRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun backWhileConfigurationIsLoadingKeepsPublishedPhoto() = verifyBack(true)
    @Test fun backBeforeRoomObservationStartsKeepsPublishedPhoto() = verifyBack(false)

    private fun verifyBack(waitForConfig: Boolean) {
        val context=compose.activity
        val order=OrderKey(42,7)
        val owner=User(userId=7)
        val sessions=mockk<UserSessionRepository> {
            every { sessionSnapshot } returns MutableStateFlow(UserSessionSnapshot(1,owner))
        }
        val dbName="photo-back-$waitForConfig"
        context.deleteDatabase(dbName)
        fun database()=Room.databaseBuilder(context,LongCareDatabase::class.java,dbName).build()
        val pipeline=UnifiedImagePipeline(context,Dispatchers.IO)
        fun repository(db:LongCareDatabase)=ImageRepository(db.orderImageDao(),pipeline,sessions,
            mockk { coEvery { getMaxServicePhotoCount() } returns 3 },mockk(),Dispatchers.IO)
        var db=database()
        val store=ViewModelStore()
        val target=OrderPhotoTarget(order,ImageType.BEFORE_CARE,owner.photoOwner())
        val output=pipeline.reservedWatermarkFile(target.captureId)
        try {
            val receiver=AppNavEntry(PhotoUploadRoute(OrderNavParams(42,7)))
            val nav=AppNavigator(mutableStateListOf<NavKey>(AppNavEntry(HomeRoute),receiver),NavigationResults())
            nav.forEntry(receiver.id).navigateToCamera(WatermarkData("服务前","","",""),target)
            val camera=nav.backStack.last() as AppNavEntry
            assertEquals(target,(camera.route as CameraRoute).target)
            val repo=repository(db)
            runBlocking {
                db.orderDao().insertOrUpdate(OrderEntityDb(42,7))
                assertNotNull(repo.capture(target) { path ->
                    val input=File.createTempFile("source-",".jpg",context.cacheDir)
                    val bitmap=Bitmap.createBitmap(240,320,Bitmap.Config.ARGB_8888)
                    input.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,90,it) }
                    bitmap.recycle()
                    val stamp=Bitmap.createBitmap(20,20,Bitmap.Config.ARGB_8888)
                    pipeline.processWatermarkedCapture(WatermarkedCaptureRequest(input,stamp,0f,0f,File(path)))
                })
            }
            assertTrue(nav.forEntry(camera.id).popBackStack())
            val gate=CompletableDeferred<Unit>()
            val config=mockk<ServicePhotoConfigProvider> {
                coEvery { getMaxServicePhotoCount() } coAnswers { if(waitForConfig) gate.await(); 3 }
            }
            val reading=object: OrderImageRepository by repo {
                override fun observeImagesByOrderId(orderKey:OrderKey): Flow<List<OrderImageEntity>> = flow {
                    if(!waitForConfig) gate.await()
                    emitAll(repo.observeImagesByOrderId(orderKey))
                }
            }
            val vm=PhotoProcessingViewModel(sessions,mockk(),reading,repo,config,mockk(relaxed=true),SavedStateHandle())
            store.put("photo",vm)
            val detail=mockk<SharedOrderDetailViewModel>(relaxed=true)
            val actions=PhotoUploadActions({ nav.forEntry(receiver.id).popBackStack() },{_,_->})
            compose.setContent {
                LongCareTheme {
                    if(nav.backStack.last()==receiver) PhotoUploadScreen(actions,order,vm,detail) else Text("返回")
                }
            }
            compose.waitForIdle()
            compose.runOnIdle { context.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
            assertEquals(HomeRoute,(nav.backStack.last() as AppNavEntry).route)
            store.clear()
            gate.complete(Unit)
            db.close()
            db=database()
            val restored=runBlocking { repository(db).getImagesByOrderId(order) }.single()
            assertEquals(target.captureId,restored.captureId)
            assertTrue(output.length()>0)
        } finally {
            store.clear()
            db.close()
            context.deleteDatabase(dbName)
            output.delete()
        }
    }
}
