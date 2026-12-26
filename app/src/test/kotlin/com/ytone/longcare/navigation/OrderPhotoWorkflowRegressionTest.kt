package com.ytone.longcare.navigation

import androidx.compose.ui.test.assertIsNotEnabled
import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.features.serviceorders.ui.ServiceOrdersListScreenLayout
import com.ytone.longcare.features.serviceorders.api.ServiceOrdersListActions
import com.ytone.longcare.features.identification.vm.IdentificationState
import com.ytone.longcare.data.repository.UserSessionTracker
import android.os.Looper
import android.database.DatabaseUtils
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.runtime.getValue
import androidx.compose.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ytone.longcare.features.maindashboard.ui.OrderTabLayout
import com.ytone.longcare.features.maindashboard.vm.MainDashboardViewModel
import com.ytone.longcare.features.maindashboard.api.MainDashboardActions
import com.ytone.longcare.features.home.vm.HomeSharedViewModel
import com.ytone.longcare.features.endservice.ui.EndServiceSelectionScreen
import com.ytone.longcare.features.endservice.vm.EndServiceSelectionViewModel
import com.ytone.longcare.features.endservice.api.EndServiceSelectionActions
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.repository.SessionState
import com.ytone.longcare.features.identification.domain.UploadElderPhotoResult
import com.ytone.longcare.data.database.entity.CheckoutPhase
import com.ytone.longcare.features.identification.vm.PhotoUploadState
import com.ytone.longcare.domain.order.ServiceOrderLifecycle
import com.ytone.longcare.model.result.ApiResult
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.squareup.moshi.Moshi
import com.ytone.longcare.api.LongCareApiService
import com.ytone.longcare.common.config.RuntimeConfigProvider
import com.ytone.longcare.common.image.UnifiedImagePipeline
import com.ytone.longcare.common.json.UnitJsonAdapter
import com.ytone.longcare.common.utils.PrivacyConsentManager
import com.ytone.longcare.data.database.LongCareDatabase
import com.ytone.longcare.data.database.entity.OrderEntityDb
import com.ytone.longcare.data.repository.ImageRepository
import com.ytone.longcare.data.repository.OrderRepositoryImpl
import com.ytone.longcare.di.NetworkDataModule
import com.ytone.longcare.domain.faceauth.FaceVerificationConfigProvider
import com.ytone.longcare.domain.location.LocationFacade
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.domain.repository.CheckoutLocationRejected
import com.ytone.longcare.domain.repository.OrderPhotoCheckout
import com.ytone.longcare.domain.repository.UnconfirmedCheckout
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.features.identification.api.IdentificationActions
import com.ytone.longcare.features.identification.domain.UploadElderPhotoUseCase
import com.ytone.longcare.features.identification.ui.IdentificationScreenEffects
import com.ytone.longcare.features.identification.vm.FaceVerificationState
import com.ytone.longcare.features.identification.vm.IdentificationViewModel
import com.ytone.longcare.features.nfc.vm.*
import com.ytone.longcare.model.*
import com.ytone.longcare.network.interceptor.*
import com.ytone.longcare.shared.vm.SharedOrderDetailViewModel
import io.mockk.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrderPhotoWorkflowRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val actor = User(userId = 7, companyId = 2, accountId = 3)
    private val other = User(userId = 8, companyId = 2, accountId = 4)
    private val active = MutableStateFlow(UserSessionSnapshot(1, actor))
    private val sessions = mockk<UserSessionRepository> { every { sessionSnapshot } returns active }
    private val account = requireNotNull(active.value.photoAccount())
    private val order = OrderKey(42, 7)
    private val location = LocationResult(31.0, 121.0, "test")
    private val facade = mockk<LocationFacade> { every { serviceOrderLocationFailure(any()) } returns null }
    private val server = MockWebServer()
    private val payload = AtomicReference<JSONObject>()
    private val models = ViewModelStore()
    private val files = mutableListOf<File>()
    private lateinit var db: LongCareDatabase
    private lateinit var photos: ImageRepository
    private lateinit var repository: OrderRepositoryImpl
    private lateinit var api: LongCareApiService
    private lateinit var transport: OkHttpClient
    private val context: Context get() = compose.activity

    private fun open() {
        db = Room.databaseBuilder(context, LongCareDatabase::class.java, "checkout-regression").build()
        photos = ImageRepository(db.orderImageDao(), UnifiedImagePipeline(context, Dispatchers.IO), sessions,
            mockk { coEvery { getMaxServicePhotoCount() } returns 5 }, mockk(), Dispatchers.IO)
        val config = mockk<RuntimeConfigProvider> {
            every { baseUrl } returns server.url("/").toString()
            every { publicKey } returns "test"
            every { isDebug } returns false
        }
        val crypto = mockk<RequestCryptoProvider> {
            every { encryptRsaToHex(any(), any()) } returns "key"
            every { encryptAesToHex(any(), any()) } answers {
                val json = JSONObject(firstArg<ByteArray>().decodeToString())
                if (json.has("orderid")) payload.set(json)
                "ciphertext"
            }
        }
        if (::transport.isInitialized) {
            transport.connectionPool.evictAll()
            transport.dispatcher.executorService.shutdown()
        }
        transport = OkHttpClient.Builder().addInterceptor(RequestInterceptor(sessions, config, mockk(relaxed = true), crypto,
            mockk<PrivacyConsentManager> { every { isPrivacyConsented } returns false }))
            .addInterceptor(ResponseDecryptInterceptor(emptySet())).build()
        api = NetworkDataModule.provideRetrofit(transport,
            Moshi.Builder().add(Unit::class.java, UnitJsonAdapter).build(), config, mockk(relaxed = true))
            .create(LongCareApiService::class.java)
        repository = OrderRepositoryImpl(api, mockk(), photos, facade, photos, UserSessionTracker())
    }

    @Before fun setup() {
        server.start()
        context.deleteDatabase("checkout-regression")
        open()
        runBlocking { db.orderDao().insertOrUpdate(OrderEntityDb(order.orderId, order.planId)) }
    }

    @After fun cleanup() {
        models.clear()
        transport.dispatcher.cancelAll()
        transport.connectionPool.evictAll()
        transport.dispatcher.executorService.shutdown()
        server.close()
        db.close()
        context.deleteDatabase("checkout-regression")
        files.forEach { it.delete() }
    }

    private suspend fun capture(type: ImageType, key: String? = null, orderKey: OrderKey = order): OrderImageEntity {
        val target = OrderPhotoTarget(orderKey, type, requireNotNull(active.value.user).photoOwner())
        photos.capture(target) { path ->
            val file = File(path)
            requireNotNull(file.parentFile).mkdirs()
            val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            bitmap.recycle()
            files.add(file)
        }
        val row = requireNotNull(db.orderImageDao().captureById(target.captureId, orderKey.orderId, orderKey.planId, target.owner))
        if (key != null) assertEquals(1, db.orderImageDao().updateUploadSuccess(orderKey.orderId, orderKey.planId,
            target.owner, row.id, ImageUploadStatus.SUCCESS.value, key))
        return if (type == ImageType.ELDER_VERIFICATION) requireNotNull(photos.elderPhoto(orderKey))
            else photos.getImagesByOrderId(orderKey).single { it.id == row.id }
    }

    private suspend fun stored(photo: OrderImageEntity) = db.orderImageDao().ownedPhoto(
        photo.orderId, requireNotNull(photo.capturePlanId), requireNotNull(photo.captureOwner), photo.id,
    )

    private suspend fun prepare() = (photos.prepare(order, account) as CheckoutPreparation.Ready).checkout

    private fun success() = MockResponse.Builder().body("""{"resultCode":1000,"resultMsg":"ok","data":{"trueServiceTime":12}}""").build()

    private fun delayedSuccess(path: String, received: CountDownLatch, release: CountDownLatch) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                check(request.url.encodedPath == path && request.method == "POST")
                received.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return success()
            }
        }
    }

    @Test fun pendingMiddlePhotoBlocksCheckoutAndLateSuccessOnlyDeletesOriginalMembers() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "a.before")
        val after = capture(ImageType.AFTER_CARE, "a.after")
        val middle = capture(ImageType.CENTER_CARE)
        assertNull(photos.checkoutAccountIfReady(order))
        assertEquals(CheckoutPreparation.PhotosRequired, photos.prepare(order, account))
        assertTrue(File(requireNotNull(middle.localPath)).isFile)
        assertEquals(0, server.requestCount)
        assertEquals(1, db.orderImageDao().updateUploadSuccess(42, 7, account.owner, middle.id, 2, "a.middle"))
        active.value = UserSessionSnapshot(2, other)
        val foreign = capture(ImageType.BEFORE_CARE, "b.before")
        active.value = UserSessionSnapshot(3, actor)
        val newAccount = requireNotNull(active.value.photoAccount())
        db.orderDao().insertOrUpdate(OrderEntityDb(43, 8))
        val separatePlan = capture(ImageType.AFTER_CARE, "other.plan", OrderKey(43, 8))
        val checkout = (photos.prepare(order, newAccount) as CheckoutPreparation.Ready).checkout
        assertEquals(listOf(before.id, after.id, middle.id), checkout.photos.map { it.id })
        assertTrue(runCatching { photos.deleteImage(order, middle.id) }.isFailure)
        assertTrue(runCatching { capture(ImageType.CENTER_CARE) }.isFailure)
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        delayedSuccess("/V1/Service/EndOrder", received, release)
        val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
        val lifecycle = mockk<ServiceOrderLifecycle>(relaxed = true)
        val job = launch(Dispatchers.Default) {
            executeEndOrderRequest(lifecycle, repository, NfcOrderCompletionDelegate(mockk(relaxed = true), photos,
                mockk(relaxed = true)), ui, checkout, "tag", listOf(1), { fail("Location") }, location, 1,
                NfcUserMessages("net", "details", "loc", "unavailable"))
        }
        try {
            assertTrue(received.await(8, TimeUnit.SECONDS))
            active.value = UserSessionSnapshot(4, other)
        } finally { release.countDown() }
        job.join()
        assertEquals(1, server.requestCount)
        assertEquals(listOf("a.before", "a.middle", "a.after"),
            listOf("beginImgList", "centerImgList", "endImgList").map {
                payload.get().getJSONArray(it).also { keys -> assertEquals(1, keys.length()) }.getString(0)
            })
        for (member in listOf(before, middle, after)) {
            assertNull(stored(member))
            assertFalse(File(requireNotNull(member.localPath)).exists())
        }
        for (retained in listOf(foreign, separatePlan)) {
            assertNotNull(stored(retained))
            assertTrue(File(requireNotNull(retained.localPath)).isFile)
        }
        verify(exactly = 0) { lifecycle.onOrderEnded(any(), any()) }
        assertTrue(ui.value is NfcSignInUiState.Initial)
        active.value = UserSessionSnapshot(5, actor)
        assertEquals(CheckoutPreparation.Confirmed(12), photos.existing(order, requireNotNull(active.value.photoAccount())))
    }

    private fun checkoutDelegate(ui: MutableStateFlow<NfcSignInUiState>, checkouts: OrderPhotoCheckout = photos) = NfcOrderWorkflowDelegate(
        facade, mockk(relaxed = true), mockk(relaxed = true), repository, mockk(relaxed = true), checkouts,
        mockk(relaxed = true), ui, NfcUserMessages("network", "detail", "bind", "location",
            submissionInterrupted = "unconfirmed", photosRequired = "upload required"), CoroutineScope(Dispatchers.Default),
    )

    @Test fun nfcRechecksPhotosAddedAfterSelectionBeforeRequestingFinalLocation() = runBlocking {
        capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        assertEquals(account, photos.checkoutAccountIfReady(order))
        val middle = capture(ImageType.CENTER_CARE)
        server.enqueue(MockResponse.Builder().body("""{"resultCode":1000,"resultMsg":"ok","data":{}}""").build())
        val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
        checkoutDelegate(ui).endOrder(order, "tag", listOf(1), account) {
            error("A pending photo must block checkout before location")
        }
        val error = ui.value as NfcSignInUiState.Error
        assertEquals("upload required", error.message)
        assertTrue(error.needsPhotoUpload)
        assertEquals("/V1/Service/CheckEndOrder", server.takeRequest(1, TimeUnit.SECONDS)?.url?.encodedPath)
        assertEquals(1, server.requestCount)
        assertTrue(File(requireNotNull(middle.localPath)).isFile)
    }

    @Test fun retryAfterWithLostBusinessReceiptRetainsFilesAndStopsAllLaterSubmissions() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val checkout = prepare()
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").build())
        server.enqueue(success())
        assertTrue(repository.endOrder(checkout, "tag", listOf(1), location, 1) is ApiResult.Exception)
        assertEquals(1, server.requestCount)
        db.close()
        open()
        assertEquals(CheckoutPreparation.Unknown, photos.prepare(order, account))
        assertTrue(File(requireNotNull(before.localPath)).isFile)
        assertNotNull(stored(before))
        assertTrue(runCatching { photos.deleteImage(order, before.id) }.isFailure)
        val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
        checkoutDelegate(ui).endOrder(order, "tag", listOf(1), account) { error("No retry") }
        assertEquals("unconfirmed", (ui.value as NfcSignInUiState.Error).message)
        assertEquals(1, server.requestCount)
    }

    @Test fun secondNfcPageWaitsForTheOriginalCheckoutAndNeverPostsAgain() = runBlocking {
        capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val checkout = prepare()
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        delayedSuccess("/V1/Service/EndOrder", received, release)
        val sender = async(Dispatchers.Default) { repository.endOrder(checkout, "tag", listOf(1), location, 1) }
        val waiting = CompletableDeferred<Unit>()
        val observing = object : OrderPhotoCheckout by photos {
            override suspend fun awaitReceipt(order: OrderKey, account: PhotoAccount, attemptId: String): CheckoutPreparation? {
                waiting.complete(Unit)
                return photos.awaitReceipt(order, account, attemptId)
            }
        }
        val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
        val observer = launch(Dispatchers.Default) {
            checkoutDelegate(ui, observing).endOrder(order, "tag", listOf(1), account) { error("Second location") }
        }
        try {
            assertTrue(received.await(8, TimeUnit.SECONDS))
            withTimeout(8_000) { waiting.await() }
            assertEquals(NfcSignInUiState.Loading(NfcLoadingReason.SUBMITTING), ui.value)
        } finally { release.countDown() }
        withTimeout(8_000) { observer.join() }
        assertTrue(sender.await() is ApiResult.Success)
        assertTrue(ui.value is NfcSignInUiState.Success)
        assertEquals(1, server.requestCount)
    }

    @Test fun releasedUnsentPreparationReturnsTheWaitingPageToScanWithoutPosting() = runBlocking {
        capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val checkout = prepare()
        val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
        val observer = launch(Dispatchers.Default) {
            checkoutDelegate(ui).endOrder(order, "tag", listOf(1), account) { error("No new submission") }
        }
        withTimeout(8_000) { ui.first { it is NfcSignInUiState.Loading } }
        photos.releasePreparation(checkout)
        withTimeout(8_000) { observer.join() }
        assertEquals(NfcSignInUiState.Initial, ui.value)
        assertNull(photos.existing(order, account))
        assertEquals(0, server.requestCount)
    }

    @Test fun failedLocalCheckoutReceiptWriteIsRetriedWithoutAnotherEndOrder() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val checkout = prepare()
        val handle = db.openHelper.writableDatabase
        handle.execSQL("""CREATE TRIGGER fail_checkout_receipt BEFORE UPDATE OF phase ON photo_checkouts
            WHEN NEW.phase='CONFIRMED' BEGIN SELECT RAISE(ABORT, 'injected settlement failure'); END""")
        server.enqueue(success())
        val failure = try {
            runCatching { repository.endOrder(checkout, "tag", listOf(1), location, 1) }.exceptionOrNull()
        } finally { handle.execSQL("DROP TRIGGER fail_checkout_receipt") }
        assertTrue(failure is UnconfirmedCheckout)
        assertTrue(File(requireNotNull(before.localPath)).isFile)
        assertEquals(CheckoutPreparation.Confirmed(12), photos.existing(order, account))
        assertFalse(File(requireNotNull(before.localPath)).exists())
        assertEquals(1, server.requestCount)
    }

    @Test fun sessionChangeBeforeWireCannotSendUnderNextAccountAndExplicitRefusalIsRetryable() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val first = prepare()
        every { facade.serviceOrderLocationFailure(any()) } answers {
            active.value = UserSessionSnapshot(2, other)
            null
        }
        val blocked = repository.endOrder(first, "tag", listOf(1), location, 1)
        assertTrue(blocked is ApiResult.Exception)
        assertEquals(0, server.requestCount)
        active.value = UserSessionSnapshot(3, actor)
        val restoredAccount = requireNotNull(active.value.photoAccount())
        assertNull(photos.existing(order, restoredAccount))
        every { facade.serviceOrderLocationFailure(any()) } returns null
        val retry = (photos.prepare(order, restoredAccount) as CheckoutPreparation.Ready).checkout
        server.enqueue(MockResponse.Builder().body("""{"resultCode":2001,"resultMsg":"rejected","data":null}""").build())
        assertTrue(repository.endOrder(retry, "tag", listOf(1), location, 1) is ApiResult.Failure)
        assertEquals(1, server.requestCount)
        assertNull(photos.existing(order, restoredAccount))
        assertTrue(File(requireNotNull(before.localPath)).isFile)
    }

    @Test fun locationThatExpiresBeforeTheEncryptedBodyLeavesCheckoutRetryable() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val manifest = prepare()
        every { facade.serviceOrderLocationFailure(any()) } returnsMany listOf(null, LocationFailure.QUALITY)
        val blocked = repository.endOrder(manifest, "tag", listOf(1), location, 1) as ApiResult.Exception
        assertEquals(LocationFailure.QUALITY, (blocked.exception as CheckoutLocationRejected).failure)
        assertNull(photos.existing(order, account))
        assertTrue(File(requireNotNull(before.localPath)).isFile)
        assertTrue(photos.prepare(order, account) is CheckoutPreparation.Ready)
    }

    private fun homeOrder(inProgress: Boolean, wirePlan: Int = order.planId): OrderKey {
        val selected = MutableStateFlow(if (inProgress) 1 else 0)
        val home = mockk<HomeSharedViewModel> { every { selectedTabIndex } returns selected }
        val details = mockk<OrderDetailRepository> {
            every { getCachedOrderInfo(any()) } returns ServiceOrderInfoModel(orderId = order.orderId)
            coEvery { getSelectedProjectIds(any()) } returns listOf(1)
        }
        val dashboard = MainDashboardViewModel(mockk(relaxed = true), details, photos)
        val routed = AtomicReference<OrderKey>()
        val actions = MainDashboardActions({}, {}, { routed.set(it) }, { routed.set(it) },
            { key, _ -> routed.set(key) })
        val wire = """{"orderId":42,"planId":${wirePlan},"name":"Review client","state":${if (inProgress) 1 else 0}}"""
        val moshi = Moshi.Builder().build()
        val service = requireNotNull(moshi.adapter(ServiceOrderModel::class.java).fromJson(wire))
        val today = requireNotNull(moshi.adapter(TodayServiceOrderModel::class.java).fromJson(wire))
        compose.setContent { OrderTabLayout(listOf(today), listOf(service), actions, home, dashboard) }
        compose.onNodeWithText("Review client", substring = true).performClick()
        pumpUntil { routed.get() != null }
        return requireNotNull(routed.get())
    }

    @Test fun homeResumeUsesOriginalPendingMiddlePhotoBeforeEndOrder() = runBlocking {
        capture(ImageType.BEFORE_CARE, "before-seven")
        val middle = capture(ImageType.CENTER_CARE)
        capture(ImageType.AFTER_CARE, "after-seven")
        db.close(); open()
        val home = homeOrder(inProgress = true)
        assertEquals(order, home)
        assertNull(photos.checkoutAccountIfReady(home))
        val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
        val delegate = checkoutDelegate(ui)
        server.enqueue(success())
        delegate.endOrder(home, "tag", listOf(1), account) { error("blocked before location") }
        assertTrue((ui.value as NfcSignInUiState.Error).needsPhotoUpload)
        assertEquals("/V1/Service/CheckEndOrder", server.takeRequest().url.encodedPath)
        assertEquals(1, server.requestCount)
        assertTrue(File(requireNotNull(middle.localPath)).isFile)
        assertEquals(1, db.orderImageDao().updateUploadSuccess(42, 7, account.owner, middle.id, 2, "middle-seven"))
        server.enqueue(success()); server.enqueue(success())
        delegate.endOrder(home, "tag", listOf(1), account) { LocationRequestResult.Coordinates(location) }
        assertTrue(ui.value is NfcSignInUiState.Success)
        assertEquals("/V1/Service/CheckEndOrder", server.takeRequest().url.encodedPath)
        assertEquals("/V1/Service/EndOrder", server.takeRequest().url.encodedPath)
        assertEquals("middle-seven", payload.get().getJSONArray("centerImgList").getString(0))
    }

    @Test fun receiptLostBeforeReturningViaHomeBlocksEndOrderAcrossPlanAliases() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "a.before")
        capture(ImageType.AFTER_CARE, "a.after")
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
        assertTrue(repository.endOrder(prepare(), "tag", listOf(1), location, 1) is ApiResult.Exception)
        db.close(); open()
        val home = homeOrder(inProgress = true)
        assertEquals(order, home)
        for (attemptOrder in listOf(home, OrderKey(42, 0), OrderKey(42, 8))) {
            val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
            checkoutDelegate(ui).endOrder(attemptOrder, "tag", listOf(1), account) { error("no second POST") }
            assertEquals(if (attemptOrder == order) "unconfirmed" else "location", (ui.value as NfcSignInUiState.Error).message)
        }
        assertTrue(File(requireNotNull(before.localPath)).isFile)
        assertEquals(1, server.requestCount)
    }

    @Test fun pendingHomeRestoresOriginalUnknownElderWithoutRetakingOrReposting() = runBlocking {
        val elder = capture(ImageType.ELDER_VERIFICATION, "elder-seven")
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
        assertEquals(UploadElderPhotoResult.NeedsReview, UploadElderPhotoUseCase(photos, repository, sessions).execute(order, false))
        db.close(); open()
        val home = homeOrder(inProgress = false)
        assertEquals(order, home)
        val binding = UploadElderPhotoUseCase(photos, repository, sessions)
        for (attemptOrder in listOf(home, OrderKey(42, 0), OrderKey(42, 8))) {
            assertEquals(UploadElderPhotoResult.NeedsReview, binding.execute(attemptOrder, true))
        }
        assertEquals(elder.localUri, photos.capture(OrderPhotoTarget(home, ImageType.ELDER_VERIFICATION, account.owner)) {
            fail("An unknown photo cannot be retaken")
        })
        assertEquals(ElderPhotoBinding.UNKNOWN, stored(elder)?.binding)
        assertEquals("elder-seven", stored(elder)?.cloudKey)
        assertTrue(File(requireNotNull(elder.localPath)).isFile)
        assertEquals(1, server.requestCount)
    }

    @Test fun missingHomePlanResumesOnlyTheSingleLocallyRecordedPlan() = runBlocking {
        assertNull(photos.recordedPhotoOrder(42))
        db.orderDao().insertOrUpdate(OrderEntityDb(99, 0))
        seedConflictingPhoto(ImageType.BEFORE_CARE, OrderKey(99, 0))
        assertNull(photos.recordedPhotoOrder(99))
        capture(ImageType.CENTER_CARE)
        assertEquals(order, homeOrder(inProgress = true, wirePlan = 0))
        seedConflictingPhoto(ImageType.AFTER_CARE, OrderKey(42, 8))
        assertNull(photos.recordedPhotoOrder(42))
    }

    private fun coldSnapshot(): LongCareDatabase {
        val name = "checkout-boundaries-cold"
        context.deleteDatabase(name)
        db.openHelper.writableDatabase.execSQL(
            "VACUUM INTO " + DatabaseUtils.sqlEscapeString(context.getDatabasePath(name).path),
        )
        return Room.databaseBuilder(context, LongCareDatabase::class.java, name).build()
    }

    private fun storeFor(cold: LongCareDatabase) = ImageRepository(
        cold.orderImageDao(), UnifiedImagePipeline(context, Dispatchers.IO), sessions,
        mockk(relaxed = true), mockk(), Dispatchers.IO,
    )

    @Test fun coldStartOfTwoQueuedPostsAllowsExplicitRetryWithoutDuplicatingEitherWrite() = runBlocking {
        capture(ImageType.BEFORE_CARE, "before"); capture(ImageType.AFTER_CARE, "after")
        val elder = capture(ImageType.ELDER_VERIFICATION, "elder")
        val manifest = prepare()
        val holdReceived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val endPosts = AtomicInteger()
        val elderPosts = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                when (request.url.encodedPath) {
                    "/hold" -> { holdReceived.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                    "/V1/Service/EndOrder" -> endPosts.incrementAndGet()
                    "/V1/Service/UpUserStartImg" -> elderPosts.incrementAndGet()
                    else -> error("Unexpected request")
                }
                return success()
            }
        }
        transport.dispatcher.maxRequests = 1
        transport.dispatcher.maxRequestsPerHost = 1
        transport.newCall(okhttp3.Request.Builder().url(server.url("/hold")).build()).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {}
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) = response.close()
        })
        assertTrue(holdReceived.await(6, TimeUnit.SECONDS))
        val end = launch(Dispatchers.Default) { repository.endOrder(manifest, "tag", listOf(1), location, 1) }
        val bind = launch(Dispatchers.Default) { UploadElderPhotoUseCase(photos, repository, sessions).execute(order, false) }
        try {
            withTimeout(6_000) {
                val paths = setOf("/V1/Service/EndOrder", "/V1/Service/UpUserStartImg")
                while (transport.dispatcher.queuedCalls().map { it.request().url.encodedPath }.toSet() != paths) delay(10)
            }
            assertEquals(0, endPosts.get() + elderPosts.get())
            assertEquals(CheckoutPhase.PREPARED, db.orderImageDao().checkoutRecord(42, 7, account.owner)?.phase)
            assertEquals(ElderPhotoBinding.QUEUED, stored(elder)?.binding)
            val cold = coldSnapshot()
            try {
                val restored = storeFor(cold)
                assertNull(restored.existing(order, account))
                assertEquals(ElderPhotoBinding.REJECTED, restored.elderPhoto(order)?.binding)
                assertTrue(File(requireNotNull(elder.localPath)).isFile)
                end.cancelAndJoin(); bind.cancelAndJoin(); release.countDown()
                val remote = OrderRepositoryImpl(api, mockk(), restored, facade, restored, UserSessionTracker())
                val elderFlow = UploadElderPhotoUseCase(restored, remote, sessions)
                assertTrue(elderFlow.execute(order, false) is UploadElderPhotoResult.Error)
                assertEquals(0, elderPosts.get())
                assertEquals(UploadElderPhotoResult.Success(elder.id), elderFlow.execute(order, true))
                val retry = (restored.prepare(order, account) as CheckoutPreparation.Ready).checkout
                assertTrue(remote.endOrder(retry, "tag", listOf(1), location, 1) is ApiResult.Success)
                assertEquals(1, elderPosts.get())
                assertEquals(1, endPosts.get())
            } finally { cold.close() }
        } finally {
            end.cancelAndJoin(); bind.cancelAndJoin(); release.countDown()
            context.deleteDatabase("checkout-boundaries-cold")
        }
    }

    @Test fun coldStartAfterBodyWriteKeepsBothOriginalsAndBlocksResubmission() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before"); capture(ImageType.AFTER_CARE, "after")
        val elder = capture(ImageType.ELDER_VERIFICATION, "elder")
        val manifest = prepare()
        val received = CountDownLatch(2)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received.countDown(); check(release.await(15, TimeUnit.SECONDS))
                return success()
            }
        }
        val end = launch(Dispatchers.Default) { repository.endOrder(manifest, "tag", listOf(1), location, 1) }
        val bind = launch(Dispatchers.Default) { UploadElderPhotoUseCase(photos, repository, sessions).execute(order, false) }
        try {
            assertTrue(received.await(8, TimeUnit.SECONDS))
            assertEquals(CheckoutPhase.SENDING, db.orderImageDao().checkoutRecord(42, 7, account.owner)?.phase)
            assertEquals(ElderPhotoBinding.SENDING, stored(elder)?.binding)
            val cold = coldSnapshot()
            try {
                val restored = storeFor(cold)
                assertEquals(CheckoutPreparation.Unknown, restored.prepare(order, account))
                val remote = OrderRepositoryImpl(api, mockk(), restored, facade, restored, UserSessionTracker())
                assertEquals(UploadElderPhotoResult.NeedsReview, UploadElderPhotoUseCase(restored, remote, sessions).execute(order, true))
                assertEquals(ElderPhotoBinding.UNKNOWN, restored.elderPhoto(order)?.binding)
                assertTrue(File(requireNotNull(elder.localPath)).isFile)
                assertTrue(File(requireNotNull(before.localPath)).isFile)
                assertEquals(2, server.requestCount)
            } finally { cold.close() }
        } finally {
            release.countDown(); end.join(); bind.join()
            context.deleteDatabase("checkout-boundaries-cold")
        }
    }

    @Test fun secondElderPageJoinsTheLiveBindingAndReceivesItsStoredReceipt() = runBlocking {
        val elder = capture(ImageType.ELDER_VERIFICATION, "elder")
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        delayedSuccess("/V1/Service/UpUserStartImg", received, release)
        val first = async(Dispatchers.Default) { UploadElderPhotoUseCase(photos, repository, sessions).execute(order, false) }
        try {
            assertTrue(received.await(8, TimeUnit.SECONDS))
            assertEquals(ElderPhotoBinding.SENDING, stored(elder)?.binding)
            val observing = CompletableDeferred<Unit>()
            val secondPage = object : OrderRepository by repository {
                override suspend fun upUserStartImg(photo: OrderImageEntity, key: String, session: UserSessionSnapshot, retryRejected: Boolean): ElderBindingResult {
                    observing.complete(Unit)
                    return repository.upUserStartImg(photo, key, session, retryRejected)
                }
            }
            val second = async(Dispatchers.Default) {
                UploadElderPhotoUseCase(photos, secondPage, sessions).execute(order, true)
            }
            withTimeout(8_000) { observing.await() }
            assertFalse(second.isCompleted)
            release.countDown()
            val success = UploadElderPhotoResult.Success(elder.id)
            assertEquals(success, first.await())
            assertEquals(success, withTimeout(8_000) { second.await() })
            assertEquals(1, server.requestCount)
        } finally { release.countDown() }
    }

    @Test fun restoredNavigationDropsSelectionWhenTenantChangesWithTheSameUserId() {
        val next = User(userId=actor.userId, companyId=18, accountId=80)
        val original = runBlocking { capture(ImageType.BEFORE_CARE, "a-before") }
        active.value = UserSessionSnapshot(2, next)
        val nextPhoto = runBlocking { capture(ImageType.BEFORE_CARE, "b-before") }
        runBlocking { capture(ImageType.AFTER_CARE, "b-after") }
        active.value = UserSessionSnapshot(3, actor)
        val details = mockk<OrderDetailRepository>(relaxed = true) {
            every { getCachedOrderInfo(order) } returns ServiceOrderInfoModel(orderId = 42,
                projectList = listOf(ServiceProjectM(projectId = 71, projectName = "Review service", serviceTime = 1)))
        }
        val selection = EndServiceSelectionViewModel(details, mockk(relaxed = true), photos, sessions)
        models.put("selection", selection)
        lateinit var navigator: AppNavigator
        val restore = StateRestorationTester(compose)
        restore.setContent {
            val current by active.collectAsStateWithLifecycle()
            val session = current.user?.let { SessionState.LoggedIn(it) } ?: SessionState.LoggedOut
            AppNavigationHost(if (current.user == null) LoginRoute else HomeRoute, session.navigationIdentity()) { nav ->
                navigator = nav
                AppEntryProviderBuilder().apply {
                    destination<HomeRoute> { Text("home") }
                    destination<LoginRoute> { Text("login") }
                    destination<EndServiceSelectionRoute> { entry ->
                        val route = entry.route<EndServiceSelectionRoute>()
                        EndServiceSelectionScreen(EndServiceSelectionActions({}, { error("stale upload") }, { _,_ -> error("stale NFC") }),
                            route.orderParams.toOrderKey(), route.initialProjectIdList, route.photoOwner, route.endType, selection)
                    }
                }
            }
        }
        compose.runOnIdle { navigator.navigateToEndServiceSelection(order, 1, listOf(71), account.owner) }
        compose.waitForIdle()
        pumpUntil { selection.selectedProjectIds.value == setOf(71) }
        compose.onNodeWithText("确认结束服务").assertIsDisplayed()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        active.value = UserSessionSnapshot(4, null)
        active.value = UserSessionSnapshot(5, next)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        restore.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals(listOf(HomeRoute), navigator.backStack.map { (it as AppNavEntry).route })
        compose.onNodeWithText("确认结束服务").assertDoesNotExist()
        assertFalse(selection.ownsSelection(account.owner))
        assertTrue(File(requireNotNull(original.localPath)).isFile)
        assertTrue(File(requireNotNull(nextPhoto.localPath)).isFile)
        assertEquals(0, server.requestCount)
    }

    @Test fun oldSelectionButtonCannotAdoptNewOwnerEvenIfItsEntryIsStillVisible() {
        val details = mockk<OrderDetailRepository>(relaxed = true) {
            every { getCachedOrderInfo(order) } returns ServiceOrderInfoModel(orderId = 42,
                projectList = listOf(ServiceProjectM(projectId = 71, projectName = "Review service", serviceTime = 1)))
        }
        val vm = EndServiceSelectionViewModel(details, mockk(relaxed = true), photos, sessions)
        models.put("selection", vm)
        val callbacks = AtomicInteger()
        compose.setContent {
            EndServiceSelectionScreen(EndServiceSelectionActions({}, { callbacks.incrementAndGet() },
                { _, _ -> callbacks.incrementAndGet() }), order, listOf(71), account.owner, 1, vm)
        }
        pumpUntil { vm.selectedProjectIds.value == setOf(71) }
        active.value = UserSessionSnapshot(2, User(userId=actor.userId, companyId=18, accountId=80))
        val bBefore = runBlocking { capture(ImageType.BEFORE_CARE, "b-before") }
        runBlocking { capture(ImageType.AFTER_CARE, "b-after") }
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        compose.onNodeWithText("确认结束服务").performClick()
        compose.waitForIdle()
        assertEquals(0, callbacks.get())
        assertEquals(0, server.requestCount)
        assertTrue(File(requireNotNull(bBefore.localPath)).isFile)
        assertFalse(EndServiceSelectionViewModel(details, mockk(relaxed = true), photos, sessions).ownsSelection(account.owner))
    }

    @Test fun elderReceiptWhilePausedIsSavedAndNavigationWaitsForResume() = elderLifecycle(lost = false)
    @Test fun lostElderReceiptRetainsOriginalAndNeverResendsOnTapOrResume() = elderLifecycle(lost = true)

    @Test fun fullStopWhileBindingReceivesSuccess() = elderLifecycle(false, Lifecycle.State.CREATED)
    @Test fun fullStopWhileBindingLosesReceipt() = elderLifecycle(true, Lifecycle.State.CREATED)

    private fun elderLifecycle(lost: Boolean, background: Lifecycle.State = Lifecycle.State.STARTED) {
        val row = runBlocking { capture(ImageType.ELDER_VERIFICATION, "elder.key") }
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        if (lost) server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
        else delayedSuccess("/V1/Service/UpUserStartImg", received, release)
        val noSdk = mockk<FaceVerificationConfigProvider> { every { sessionGeneration } returns MutableStateFlow(1L) }
        val vm = IdentificationViewModel(noSdk, sessions, mockk(relaxed = true), mockk(relaxed = true), mockk(),
            UploadElderPhotoUseCase(photos, repository, sessions), mockk(), mockk(relaxed = true), SavedStateHandle())
        models.put("verification", vm)
        vm.setServicePersonVerified()
        val navigations = AtomicInteger()
        val actions = IdentificationActions({}, { _, _ -> }, {}, {}, { navigations.incrementAndGet(); true },
            MutableStateFlow(null), {}, MutableStateFlow(null), {})
        val detail = mockk<SharedOrderDetailViewModel>(relaxed = true)
        val activity = compose.activity
        compose.setContent {
            IdentificationScreenEffects(actions, order, detail, vm, null, FaceVerificationState.Idle,
                null, emptyList(), activity)
        }
        try {
            pumpUntil { if (lost) server.requestCount == 1 else received.count == 0L }
            compose.activityRule.scenario.moveToState(background)
            release.countDown()
            val expected = if (lost) ElderPhotoBinding.UNKNOWN else ElderPhotoBinding.BOUND
            pumpUntil { runBlocking { stored(row)?.binding } == expected }
            assertEquals(0, navigations.get())
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            if (!lost) pumpUntil { navigations.get() == 1 }
            else {
                val retry = CoroutineScope(Dispatchers.Main).async { vm.resumeElderPhoto(order, retryRejected = true) }
                pumpUntil { retry.isCompleted }
                assertTrue(runBlocking { retry.await() })
            }
            compose.activityRule.scenario.moveToState(background)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            pumpUntil { vm.photoUploadState.value !is PhotoUploadState.Uploading }
            assertEquals(if (lost) 0 else 1, navigations.get())
            assertEquals(1, server.requestCount)
            assertTrue(File(requireNotNull(row.localPath)).isFile)
            assertEquals("elder.key", runBlocking { photos.elderPhoto(order) }?.cloudKey)
        } finally { release.countDown() }
    }

    private fun pumpUntil(condition: () -> Boolean) = compose.waitUntil(8_000) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    // Only historical/corrupt data can assign two distinct plans to one real order.
    private suspend fun seedConflictingPhoto(type: ImageType, key: OrderKey, cloudKey: String? = null) {
        val captureId = java.util.UUID.randomUUID().toString()
        val file = UnifiedImagePipeline(context, Dispatchers.IO).reservedWatermarkFile(captureId)
        file.parentFile!!.mkdirs()
        file.writeBytes(byteArrayOf(1))
        files.add(file)
        db.orderImageDao().insertCapture(com.ytone.longcare.data.database.entity.OrderImageEntityDb(
            orderId = key.orderId, imageType = type.value, captureId = captureId, captureOwner = account.owner,
            capturePlanId = key.planId, localUri = android.net.Uri.fromFile(file).toString(), localPath = file.path,
            cloudKey = cloudKey, uploadStatus = if (cloudKey == null) 0 else ImageUploadStatus.SUCCESS.value,
        ))
    }

    @Test fun syncedMiddleImageMustSurviveOrHoldCheckoutForRetake() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val target = OrderPhotoTarget(order, ImageType.CENTER_CARE, account.owner)
        val path = UnifiedImagePipeline(context, Dispatchers.IO).reservedWatermarkFile(target.captureId)
        db.orderImageDao().reserve(com.ytone.longcare.data.database.entity.OrderImageEntityDb(
            orderId=42, imageType=target.type.value, captureId=target.captureId, captureOwner=account.owner,
            capturePlanId=7, localUri=android.net.Uri.fromFile(path).toString(), localPath=path.path,
            fileState=com.ytone.longcare.data.database.entity.PhotoFileState.RESERVED), 5)
        val staging = File(path.parentFile, ".${path.name}.tmp")
        val bytes = File(requireNotNull(before.localPath)).readBytes()
        staging.outputStream().use { it.write(bytes); it.fd.sync() }
        val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeFile(staging.path))
        assertEquals(24, bitmap.width); bitmap.recycle()
        db.close(); open()
        val ready = photos.prepare(order,account) is CheckoutPreparation.Ready
        val row = db.orderImageDao().captureById(target.captureId, 42, 7, account.owner)
        val retained = path.isFile || staging.isFile
        assertTrue("complete staged JPEG retained=$retained, capture row=${row != null}, checkout ready=$ready", retained && row != null && !ready)
    }

    private fun reviewNfcViewModel(bus: com.ytone.longcare.common.event.AppEventBus): NfcWorkflowViewModel {
        val text = mockk<com.ytone.longcare.common.text.ResourceTextResolver> {
            every { text(any()) } returns "other"
            every { text(com.ytone.longcare.R.string.nfc_submission_interrupted) } returns "submission unknown"
        }
        val vm = NfcWorkflowViewModel(repository, mockk(relaxed=true), bus, mockk(relaxed=true), facade,
            mockk(relaxed=true), photos, mockk(relaxed=true), mockk { every { isNfcSupported() } returns true }, text)
        models.put("nfc", vm)
        return vm
    }

    @Test fun precheckOnlyMustNotDisplayAnUnknownCheckout() {
        runBlocking { capture(ImageType.BEFORE_CARE, "before"); capture(ImageType.AFTER_CARE,"after") }
        val bus = com.ytone.longcare.common.event.AppEventBus()
        val vm = reviewNfcViewModel(bus)
        val received = CountDownLatch(1); val release = CountDownLatch(1)
        delayedSuccess("/V1/Service/CheckEndOrder", received, release)
        val info = EndOderInfo(projectIdList=listOf(1), photoOwner=account.owner)
        try {
            compose.runOnIdle { vm.observeScanEvents(order, SignInMode.END_ORDER, info) { LocationRequestResult.Coordinates(location) } }
            compose.waitForIdle()
            compose.runOnIdle { runBlocking { bus.send(com.ytone.longcare.common.event.AppEvent.TagScanned("tag",com.ytone.longcare.common.event.ScanSource.SYSTEM_NFC)) } }
            pumpUntil { received.count == 0L }
            assertTrue(vm.uiState.value is NfcSignInUiState.Loading)
            compose.runOnIdle {
                vm.stopScanRequests(preserveWorkflow=true)
                vm.observeScanEvents(order, SignInMode.END_ORDER, info) { LocationRequestResult.Coordinates(location) }
            }
            assertNull(runBlocking { photos.existing(order,account) })
            assertEquals(1, server.requestCount)
            assertTrue(server.takeRequest(1,TimeUnit.SECONDS)?.url?.encodedPath?.endsWith("/CheckEndOrder") == true)
            assertNotEquals("precheck only; EndOrder=0", "submission unknown", (vm.uiState.value as? NfcSignInUiState.Error)?.message)
        } finally { release.countDown() }
    }

    @Test fun queuedCheckoutMustWaitOrAllowExplicitRetryWithoutDisplayingUnknown() {
        runBlocking { capture(ImageType.BEFORE_CARE, "before"); capture(ImageType.AFTER_CARE,"after") }
        val bus = com.ytone.longcare.common.event.AppEventBus()
        val vm = reviewNfcViewModel(bus)
        val locating = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val posts = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                when(request.url.encodedPath) {
                    "/hold" -> { holding.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                    "/V1/Service/EndOrder" -> posts.incrementAndGet()
                }
                return success()
            }
        }
        transport.dispatcher.maxRequests = 1
        transport.dispatcher.maxRequestsPerHost = 1
        val info = EndOderInfo(projectIdList=listOf(1), photoOwner=account.owner)
        try {
            compose.runOnIdle { vm.observeScanEvents(order, SignInMode.END_ORDER, info) {
                locating.complete(Unit); proceed.await(); LocationRequestResult.Coordinates(location)
            } }
            compose.waitForIdle()
            compose.runOnIdle { runBlocking { bus.send(com.ytone.longcare.common.event.AppEvent.TagScanned("tag",com.ytone.longcare.common.event.ScanSource.SYSTEM_NFC)) } }
            pumpUntil { locating.isCompleted }
            transport.newCall(okhttp3.Request.Builder().url(server.url("/hold")).build()).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {}
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) = response.close()
            })
            assertTrue(holding.await(7, TimeUnit.SECONDS))
            proceed.complete(Unit)
            pumpUntil { transport.dispatcher.queuedCalls().any { it.request().url.encodedPath.endsWith("/EndOrder") } }
            assertEquals(CheckoutPhase.PREPARED, runBlocking { db.orderImageDao().checkoutRecord(42,7,account.owner)?.phase })
            compose.runOnIdle {
                vm.stopScanRequests(preserveWorkflow=true)
                vm.observeScanEvents(order, SignInMode.END_ORDER, info) { LocationRequestResult.Coordinates(location) }
            }
            compose.waitForIdle()
            assertEquals(0, posts.get())
            assertNotEquals("EndOrder still blocked in Dispatcher; no business POST was received",
                "submission unknown", (vm.uiState.value as? NfcSignInUiState.Error)?.message)
            release.countDown()
            pumpUntil { transport.dispatcher.queuedCalls().isEmpty() }
            pumpUntil {
                val phase = runBlocking { db.orderImageDao().checkoutRecord(42,7,account.owner)?.phase }
                (phase == null && posts.get() == 0) || (phase == CheckoutPhase.CONFIRMED && posts.get() == 1)
            }
        } finally { proceed.complete(Unit); release.countDown() }
    }

    @Test fun bothPositiveReceiptsMustEventuallyCleanTheElderOriginalInEitherOrder() = runBlocking {
        capture(ImageType.BEFORE_CARE,"before"); capture(ImageType.AFTER_CARE,"after")
        val elder = capture(ImageType.ELDER_VERIFICATION,"elder")
        val received = CountDownLatch(1); val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/UpUserStartImg")) {
                    received.countDown(); check(release.await(10, TimeUnit.SECONDS))
                }
                return success()
            }
        }
        val bind=async(Dispatchers.Default) { UploadElderPhotoUseCase(photos, repository, sessions).execute(order,false) }
        try {
            assertTrue(received.await(8,TimeUnit.SECONDS))
            assertTrue(repository.endOrder(prepare(),"tag",listOf(1),location,1) is ApiResult.Success)
        } finally { release.countDown() }
        assertEquals(UploadElderPhotoResult.Success(elder.id), bind.await())
        db.close(); open()
        assertTrue(photos.existing(order,account) is CheckoutPreparation.Confirmed)
        photos.elderPhoto(order)
        val original = File(requireNotNull(elder.localPath))
        val cleaned = withTimeoutOrNull(2_000) {
            while (original.exists()) delay(20)
            true
        }
        assertEquals("both receipts confirmed, cold recovery kept the known-bound original", true, cleaned)
    }

    @Test fun newCaregiverWithANewOrderNumberIsIndependentOfTheOriginalUnknownReceipts() = runBlocking {
        checkNewOrderAfterUncertainty(other, OrderKey(43, 7))
    }

    @Test fun changedPlanWithANewOrderNumberIsIndependentWithinTheSameAccount() = runBlocking {
        checkNewOrderAfterUncertainty(actor, OrderKey(43, 8))
    }

    private suspend fun checkNewOrderAfterUncertainty(nextUser: User, nextOrder: OrderKey) {
        val oldBefore = capture(ImageType.BEFORE_CARE, "old.before")
        capture(ImageType.AFTER_CARE, "old.after")
        val oldElder = capture(ImageType.ELDER_VERIFICATION, "old.elder")
        val lost = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        server.enqueue(lost)
        val oldFlow = UploadElderPhotoUseCase(photos, repository, sessions)
        assertEquals(UploadElderPhotoResult.NeedsReview, oldFlow.execute(order, false))
        server.enqueue(lost)
        assertTrue(repository.endOrder(prepare(), "tag", listOf(1), location, 1) is ApiResult.Exception)
        assertEquals(order.orderId, payload.get().getLong("orderid"))
        db.close()
        active.value = UserSessionSnapshot(2, nextUser)
        open()
        db.orderDao().insertOrUpdate(OrderEntityDb(nextOrder.orderId, nextOrder.planId))
        val newBefore = capture(ImageType.BEFORE_CARE, "new.before", nextOrder)
        capture(ImageType.CENTER_CARE, "new.middle", nextOrder)
        capture(ImageType.AFTER_CARE, "new.after", nextOrder)
        val newElder = capture(ImageType.ELDER_VERIFICATION, "new.elder", nextOrder)
        server.enqueue(success())
        val freshFlow = UploadElderPhotoUseCase(photos, repository, sessions)
        assertEquals(UploadElderPhotoResult.Success(newElder.id), freshFlow.execute(nextOrder, false))
        assertEquals(nextOrder.orderId, payload.get().getLong("orderid"))
        assertEquals("new.elder",payload.get().getJSONArray("userImgList").getString(0))
        val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
        server.enqueue(success())
        server.enqueue(success())
        checkoutDelegate(ui).endOrder(nextOrder, "tag", listOf(1), requireNotNull(active.value.photoAccount())) {
            LocationRequestResult.Coordinates(location)
        }
        assertTrue(ui.value is NfcSignInUiState.Success)
        assertEquals(nextOrder.orderId, payload.get().getLong("orderid"))
        assertEquals(listOf("new.before","new.middle","new.after"), listOf("beginImgList","centerImgList","endImgList").map {
            payload.get().getJSONArray(it).also { keys -> assertEquals(1, keys.length()) }.getString(0)
        })
        assertFalse(File(requireNotNull(newBefore.localPath)).exists())
        active.value = UserSessionSnapshot(3, actor)
        assertEquals(CheckoutPreparation.Unknown, photos.prepare(order, requireNotNull(active.value.photoAccount())))
        assertEquals(UploadElderPhotoResult.NeedsReview, freshFlow.execute(order, true))
        assertEquals(ElderPhotoBinding.UNKNOWN, stored(oldElder)?.binding)
        assertTrue(File(requireNotNull(oldElder.localPath)).isFile && File(requireNotNull(oldBefore.localPath)).isFile)
        val paths = (1..5).map { requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)).url.encodedPath }
        assertEquals(2, paths.count { it.endsWith("/UpUserStartImg") })
        assertEquals(2, paths.count { it.endsWith("/EndOrder") })
        assertEquals(5, server.requestCount)
    }

    @Test fun contradictoryPlansOnOneStoredOrderMustBeBlockedBeforeItsFirstBusinessPost() = runBlocking {
        val retained = capture(ImageType.CENTER_CARE)
        val conflicting = OrderKey(order.orderId, 8)
        seedConflictingPhoto(ImageType.BEFORE_CARE, conflicting, "conflicting.before")
        seedConflictingPhoto(ImageType.AFTER_CARE, conflicting, "conflicting.after")
        db.close(); open()
        val result = photos.prepare(conflicting, account)
        assertFalse("conflicting persisted plans on order 42 allowed a manifest without original middle row ${retained.id}: $result", result is CheckoutPreparation.Ready)
    }

    @Test fun localClaimFailureBeforeAnyNetworkWriteMustBeReportedAsUnsent() = runBlocking {
        val elder = capture(ImageType.ELDER_VERIFICATION, "elder")
        val dbHandle = db.openHelper.writableDatabase
        dbHandle.execSQL("""CREATE TRIGGER fail_claim BEFORE UPDATE OF binding ON order_images
            WHEN NEW.binding='QUEUED' BEGIN SELECT RAISE(ABORT, 'injected claim failure'); END""")
        val flow = UploadElderPhotoUseCase(photos, repository, sessions)
        val result = try { flow.execute(order, false) } finally { dbHandle.execSQL("DROP TRIGGER fail_claim") }
        assertEquals(0, server.requestCount)
        assertEquals(ElderPhotoBinding.READY, stored(elder)?.binding)
        assertTrue(File(requireNotNull(elder.localPath)).isFile)
        assertNotEquals("failed committing QUEUED, READY persists, UpUserStartImg=0", UploadElderPhotoResult.NeedsReview, result)
    }

    @Test fun losingALocalReceiptWriteMustNotLeaveALivePageWaitingForACompletedSender() = runBlocking {
        val elder = capture(ImageType.ELDER_VERIFICATION, "elder")
        val dbHandle = db.openHelper.writableDatabase
        dbHandle.execSQL("""CREATE TRIGGER fail_receipt BEFORE UPDATE OF binding ON order_images
            WHEN NEW.binding='BOUND' BEGIN SELECT RAISE(ABORT, 'injected settlement failure'); END""")
        val flow = UploadElderPhotoUseCase(photos, repository, sessions)
        server.enqueue(success())
        val first = try { flow.execute(order, false) } finally { dbHandle.execSQL("DROP TRIGGER fail_receipt") }
        assertEquals(UploadElderPhotoResult.NeedsReview, first)
        assertEquals(ElderPhotoBinding.SENDING, stored(elder)?.binding)
        val again = withTimeout(5_000) { flow.execute(order, true) }
        assertTrue(File(requireNotNull(elder.localPath)).isFile)
        assertEquals(1, server.requestCount)
        assertEquals(UploadElderPhotoResult.Success(elder.id), again)
        assertEquals(ElderPhotoBinding.BOUND, stored(elder)?.binding)
    }

    @Test fun pendingListPreservesTheWirePlanBeforeFirstPhoto() {
        val destination = clickPendingPlan(order.planId)
        assertEquals(order, destination)
        val result = runBlocking { UploadElderPhotoUseCase(photos, repository, sessions).execute(destination, false) }
        assertEquals(UploadElderPhotoResult.NoPhoto, result)
    }

    @Test fun pendingListRecoversTheOnlyLocalPlanWhenWireIdIsMissing() {
        runBlocking { capture(ImageType.BEFORE_CARE, "before") }
        assertEquals(order, clickPendingPlan(0))
    }

    private fun clickPendingPlan(plan: Int): OrderKey {
        val selected = AtomicReference<OrderKey>()
        val today = TodayServiceOrderModel(orderId = 42, planId = plan, name = "Review client", state = 0)
        val dashboard = MainDashboardViewModel(mockk(relaxed = true), mockk(), photos)
        models.put("dashboard", dashboard)
        val actions = ServiceOrdersListActions({}, { selected.set(it) }, { error("Unexpected service record") })
        compose.setContent {
            ServiceOrdersListScreenLayout("List", "Empty", "Subtitle", listOf(today), true, actions, dashboard::resolveOrder)
        }
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        compose.onNodeWithText("Review client", substring = true).performClick()
        pumpUntil { selected.get() != null }
        return selected.get()
    }

    @Test fun confirmedProjectsRemainFrozenFromSelectionToEndOrder() {
        val details = mockk<OrderDetailRepository> {
            every { getCachedOrderInfo(order) } returns ServiceOrderInfoModel(orderId = 42,
                projectList = listOf(ServiceProjectM(projectId = 71, projectName = "Review service", serviceTime = 1)))
        }
        val gate = CompletableDeferred<PhotoAccount?>()
        val pending = CompletableDeferred<Unit>()
        val images = mockk<OrderImageRepository>()
        coEvery { images.checkoutAccountIfReady(order) } coAnswers { pending.complete(Unit); gate.await() }
        val vm = EndServiceSelectionViewModel(details, mockk(relaxed = true), images, sessions)
        models.put("selection", vm)
        val sent = AtomicReference<EndOderInfo>()
        compose.setContent {
            EndServiceSelectionScreen(EndServiceSelectionActions({}, { error("Unexpected upload") },
                { _, data -> sent.set(data) }), order, listOf(71), account.owner, 1, vm)
        }
        pumpUntil { vm.selectedProjectIds.value == setOf(71) }
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        compose.onNodeWithText("确认结束服务").performClick()
        pumpUntil { pending.isCompleted }
        compose.onNodeWithText("全选").assertIsNotEnabled()
        compose.runOnIdle { vm.deselectAll() }
        gate.complete(account)
        pumpUntil { sent.get() != null }
        val info = sent.get()
        assertEquals(listOf(71), info.projectIdList)
        assertEquals(account.owner, info.photoOwner)
        runBlocking {
            capture(ImageType.BEFORE_CARE, "before")
            capture(ImageType.AFTER_CARE, "after")
            server.enqueue(success())
            server.enqueue(success())
            val ui = MutableStateFlow<NfcSignInUiState>(NfcSignInUiState.Initial)
            checkoutDelegate(ui).endOrder(order, "card", info.projectIdList, account) {
                LocationRequestResult.Coordinates(location)
            }
        }
        assertEquals("/V1/Service/CheckEndOrder", server.takeRequest(1, TimeUnit.SECONDS)?.url?.encodedPath)
        assertEquals("/V1/Service/EndOrder", server.takeRequest(1, TimeUnit.SECONDS)?.url?.encodedPath)
        assertEquals("[71]", payload.get().getJSONArray("porjectIdList").toString())
    }

    @Test fun newLoginNeedsStaffVerificationBeforeReusingElderReceipt() {
        val row = runBlocking { capture(ImageType.ELDER_VERIFICATION, "elder.key") }
        val dao = db.orderImageDao()
        runBlocking {
            assertTrue(dao.queueBinding(row.id, 42, 7, account.owner, "elder.key", false))
            assertEquals(1, dao.startBinding(row.id, 42, 7, account.owner))
            dao.settleBinding(row.id, 42, 7, account.owner, ElderPhotoBinding.BOUND)
        }
        active.value = UserSessionSnapshot(2, null)
        active.value = UserSessionSnapshot(3, actor)
        val noSdk = mockk<FaceVerificationConfigProvider> { every { sessionGeneration } returns MutableStateFlow(3L) }
        val vm = IdentificationViewModel(noSdk, sessions, mockk(relaxed = true), mockk(relaxed = true), mockk(),
            UploadElderPhotoUseCase(photos, repository, sessions), mockk(), mockk(relaxed = true), SavedStateHandle())
        models.put("verification", vm)
        val navigations = AtomicInteger()
        val actions = IdentificationActions({}, { _, _ -> }, {}, {}, { navigations.incrementAndGet(); true },
            MutableStateFlow(null), {}, MutableStateFlow(null), {})
        val detail = mockk<SharedOrderDetailViewModel>(relaxed = true)
        val activity = compose.activity
        compose.setContent {
            IdentificationScreenEffects(actions, order, detail, vm, null, FaceVerificationState.Idle,
                null, emptyList(), activity)
        }
        compose.waitForIdle()
        runBlocking { vm.resumeElderPhoto(order, retryRejected = true) }
        assertEquals(IdentificationState.INITIAL, vm.identificationState.value)
        assertEquals(0, navigations.get())
        assertFalse(vm.canSelectService())
        compose.runOnIdle { vm.setServicePersonVerified() }
        pumpUntil { navigations.get() == 1 }
        assertTrue(vm.canSelectService())
        assertEquals(0, server.requestCount)
        active.value = UserSessionSnapshot(4, actor)
        assertFalse(vm.canSelectService())
    }

    @Test fun confirmedFilesAreCleanedOnColdStartWithoutReopeningCompletedOrder() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before")
        val after = capture(ImageType.AFTER_CARE, "after")
        val elder = capture(ImageType.ELDER_VERIFICATION, "elder")
        val dao = db.orderImageDao()
        assertTrue(dao.queueBinding(elder.id, 42, 7, account.owner, "elder", false))
        assertEquals(1, dao.startBinding(elder.id, 42, 7, account.owner))
        dao.settleBinding(elder.id, 42, 7, account.owner, ElderPhotoBinding.BOUND)
        val checkout = prepare()
        photos.startSending(checkout)
        // Kill between the Room transaction and the first file operation.
        dao.acknowledge(checkout, 12)
        db.close()
        open()
        active.value = UserSessionSnapshot(2, other)
        photos.resumePendingRemovals()
        val originals = listOf(before, after, elder)
        originals.forEach { assertTrue(File(requireNotNull(it.localPath)).exists()) }
        active.value = UserSessionSnapshot(3, actor)
        val current = requireNotNull(active.value.photoAccount())
        photos.existing(OrderKey(43, 8), current)
        originals.forEach {
            assertFalse(File(requireNotNull(it.localPath)).exists())
            assertNull(stored(it))
        }
        assertEquals(CheckoutPreparation.Confirmed(12), photos.existing(order, current))
        assertEquals(0, server.requestCount)
    }

    @Test fun deletingAManifestMemberWhileLocatingCannotSendAnIncompleteOrder() = runBlocking {
        val before = capture(ImageType.BEFORE_CARE, "before")
        capture(ImageType.AFTER_CARE, "after")
        val checkout = prepare()
        assertTrue(runCatching { photos.deleteImage(order, before.id) }.isFailure)
        // Also exercise a change outside the normal write guards.
        db.openHelper.writableDatabase.execSQL("DELETE FROM order_images WHERE id=?", arrayOf(before.id))
        assertTrue(runCatching { photos.startSending(checkout) }.isFailure)
        photos.releasePreparation(checkout)
        assertNull(photos.existing(order, account))
        assertEquals(0, server.requestCount)
    }
}
