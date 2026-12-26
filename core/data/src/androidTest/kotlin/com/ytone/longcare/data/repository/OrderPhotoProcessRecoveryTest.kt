package com.ytone.longcare.data.repository

import android.graphics.Bitmap
import android.net.Uri
import android.os.Process
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ytone.longcare.api.LongCareApiService
import com.ytone.longcare.common.config.RuntimeConfigProvider
import com.ytone.longcare.common.image.UnifiedImagePipeline
import com.ytone.longcare.common.utils.PrivacyConsentManager
import com.ytone.longcare.data.database.LongCareDatabase
import com.ytone.longcare.data.database.entity.CheckoutPhase
import com.ytone.longcare.data.database.entity.OrderEntityDb
import com.ytone.longcare.data.database.entity.OrderImageEntityDb
import com.ytone.longcare.data.database.entity.PhotoFileState
import com.ytone.longcare.di.NetworkDataModule
import com.ytone.longcare.domain.location.LocationFacade
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.domain.system.ServicePhotoConfigProvider
import com.ytone.longcare.model.*
import com.ytone.longcare.model.result.ApiResult
import com.ytone.longcare.network.interceptor.RequestCryptoProvider
import com.ytone.longcare.network.interceptor.RequestDeviceInfoProvider
import com.ytone.longcare.network.interceptor.RequestInterceptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The external driver kills this isolated test APK while its peer HTTP server stays alive. */
@RunWith(AndroidJUnit4::class)
class OrderPhotoProcessRecoveryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val name = "test-photo-process-recovery"
    private val sent = OrderKey(4101, 7)
    private val queued = OrderKey(4102, 8)
    private val staged = OrderKey(4103, 9)
    private val damaged = OrderKey(4104, 10)
    private val session = UserSessionSnapshot(1, User(companyId=2, accountId=3, userId=7))
    private val account = requireNotNull(session.photoAccount())
    private val sessions = object : UserSessionRepository by unused<UserSessionRepository>() {
        override val sessionSnapshot = MutableStateFlow(session)
    }
    private val pipeline = UnifiedImagePipeline(context, Dispatchers.IO)
    private val jpeg by lazy {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        ByteArrayOutputStream().use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out))
            bitmap.recycle()
            out.toByteArray()
        }
    }
    private val digest by lazy { MessageDigest.getInstance("SHA-256").digest(jpeg).joinToString("") { "%02x".format(it) } }
    private fun target(order: OrderKey, type: ImageType) = OrderPhotoTarget(order,type,account.owner,
        UUID.nameUUIDFromBytes("process-test-${order.orderId}-$type".toByteArray()).toString())
    private fun file(order: OrderKey, type: ImageType) = pipeline.reservedWatermarkFile(target(order,type).captureId)
    private fun open() = Room.databaseBuilder(context, LongCareDatabase::class.java, name).build()
    private fun store(db: LongCareDatabase) = ImageRepository(db.orderImageDao(), pipeline, sessions,
        object : ServicePhotoConfigProvider { override suspend fun getMaxServicePhotoCount() = 4 }, unused(), Dispatchers.IO)

    @Test fun recover() = runBlocking {
        val stage = args.getString("photoStage")
        if (stage != "recover") {
            context.deleteDatabase(name)
            File(context.filesDir,"photo-ready-pid").delete()
            File(context.filesDir,"photo-recovered-pid").delete()
            val db = open()
            try {
                val images = store(db)
                for (order in listOf(sent, queued, staged, damaged)) db.orderDao().insertOrUpdate(OrderEntityDb(order.orderId,order.planId))
                seedStaging(db, staged, jpeg)
                seedUploaded(db, images, damaged)
                seedStaging(db, damaged, jpeg.clone().apply { this[size / 2] = (this[size / 2] + 1).toByte() })
                if (stage == "send") holdRequests(db, images)
            } finally { db.close() }
        }
        val db = open()
        try {
            val images = store(db)
            assertFalse(images.getImagesByOrderId(staged).single().needsRetake)
            assertArrayEquals(jpeg, file(staged,ImageType.CENTER_CARE).readBytes())
            val broken = images.getImagesByOrderId(damaged).single { it.imageType == ImageType.CENTER_CARE.value }
            assertTrue(broken.needsRetake)
            val target = file(damaged, ImageType.CENTER_CARE)
            assertTrue(File(target.parentFile, ".${target.name}.$digest.tmp").isFile)
            assertEquals(CheckoutPreparation.PhotosRequired, images.prepare(damaged, account))
            if (stage == "recover") verifyReceipts(db, images)
        } finally { db.close() }
    }

    private suspend fun seedStaging(db: LongCareDatabase, order: OrderKey, bytes: ByteArray) {
        val target = target(order, ImageType.CENTER_CARE)
        val file = file(order, target.type)
        file.parentFile!!.mkdirs()
        file.delete()
        val row = db.orderImageDao().reserve(OrderImageEntityDb(orderId=order.orderId, imageType=target.type.value,
            localUri=Uri.fromFile(file).toString(), localPath=file.path, captureId=target.captureId,
            captureOwner=account.owner, capturePlanId=order.planId, fileState=PhotoFileState.RESERVED), 4)
        assertEquals(1, db.orderImageDao().markShutter(row.id))
        assertEquals(1, db.orderImageDao().recordEncoding(row.id,jpeg.size.toLong(),digest))
        File(file.parentFile,".${file.name}.$digest.tmp").outputStream().use { it.write(bytes); it.fd.sync() }
    }

    private suspend fun seedUploaded(db: LongCareDatabase, images: ImageRepository, order: OrderKey) {
        for (type in listOf(ImageType.BEFORE_CARE, ImageType.AFTER_CARE, ImageType.ELDER_VERIFICATION)) {
            val target = target(order,type)
            images.capture(target) { path ->
                markShutter()
                recordEncoding(jpeg.size.toLong(),digest)
                File(path).writeBytes(jpeg)
            }
            val row = requireNotNull(db.orderImageDao().captureById(target.captureId, order.orderId, order.planId, account.owner))
            assertEquals(1, db.orderImageDao().updateUploadSuccess(order.orderId,order.planId,account.owner,row.id,2,target.captureId))
        }
    }

    private fun endpoint(images: ImageRepository, client: OkHttpClient): OrderRepositoryImpl {
        val config = object : RuntimeConfigProvider {
            override val baseUrl = "http://127.0.0.1:${args.getString("photoPort")}/"
            override val useMockData = false
            override val isDebug = false
            override val publicKey = "test"
        }
        val device = object : RequestDeviceInfoProvider {
            override fun getAppVersionCode() = 1L
            override fun getAppVersionName() = "test"
            override fun getAppInstanceId() = "test"
        }
        val crypto = object : RequestCryptoProvider {
            override fun encryptAesToHex(data: ByteArray, key: String) = data.decodeToString()
            override fun encryptRsaToHex(data: String, publicKey: String) = "test"
        }
        val http = client.newBuilder().addInterceptor(RequestInterceptor(sessions,config,device,crypto,PrivacyConsentManager(context))).build()
        val api = NetworkDataModule.provideRetrofit(http,NetworkDataModule.provideMoshi(),config,unused()).create(LongCareApiService::class.java)
        val locations = object : LocationFacade by unused<LocationFacade>() {
            override fun serviceOrderLocationFailure(location: LocationResult) = null
        }
        return OrderRepositoryImpl(api, unused(), images, locations, images, UserSessionTracker())
    }

    private suspend fun holdRequests(db: LongCareDatabase, images: ImageRepository) = coroutineScope {
        val client=OkHttpClient()
        client.dispatcher.maxRequests = 2
        client.dispatcher.maxRequestsPerHost = 2
        val repository = endpoint(images,client)
        for (order in listOf(sent,queued)) {
            seedUploaded(db, images, order)
            val manifest = (images.prepare(order,account) as CheckoutPreparation.Ready).checkout
            val elder = requireNotNull(images.elderPhoto(order))
            launch(Dispatchers.IO) { repository.endOrder(manifest,"tag",listOf(1),LocationResult(31.0,121.0,"test"),1) }
            launch(Dispatchers.IO) { repository.upUserStartImg(elder,requireNotNull(elder.cloudKey),session,false) }
            if (order == sent) withTimeout(12_000) {
                while (db.orderImageDao().checkoutRecord(sent.orderId,sent.planId,account.owner)?.phase != CheckoutPhase.SENDING ||
                    db.orderImageDao().elderFile(sent.orderId,sent.planId,account.owner)?.binding != ElderPhotoBinding.SENDING) delay(20)
            }
        }
        withTimeout(12_000) { while (client.dispatcher.queuedCallsCount() != 2) delay(20) }
        File(context.filesDir,"photo-ready-pid").writeText(Process.myPid().toString())
    }

    private suspend fun verifyReceipts(db: LongCareDatabase, images: ImageRepository) {
        val originalPid = File(context.filesDir,"photo-ready-pid").readText().toInt()
        assertNotEquals(originalPid, Process.myPid())
        val repository=endpoint(images,OkHttpClient())
        assertEquals(CheckoutPreparation.Unknown, images.prepare(sent,account))
        val original = requireNotNull(images.elderPhoto(sent))
        assertEquals(ElderPhotoBinding.UNKNOWN, original.binding)
        repeat(2) { assertEquals(ElderBindingResult.Unknown, repository.upUserStartImg(original,requireNotNull(original.cloudKey),session,true)) }
        assertArrayEquals(jpeg, file(sent,ImageType.BEFORE_CARE).readBytes())
        assertArrayEquals(jpeg, file(sent,ImageType.ELDER_VERIFICATION).readBytes())
        assertNull(images.existing(queued,account))
        val unsent = requireNotNull(images.elderPhoto(queued))
        assertEquals(ElderPhotoBinding.REJECTED, unsent.binding)
        val retry = (images.prepare(queued,account) as CheckoutPreparation.Ready).checkout
        assertEquals(ElderBindingResult.Success, repository.upUserStartImg(unsent,requireNotNull(unsent.cloudKey),session,true))
        val result = repository.endOrder(retry,"tag",listOf(1),LocationResult(31.0,121.0,"test"),1)
        if (result is ApiResult.Exception) throw AssertionError("Explicit checkout retry failed", result.exception)
        assertTrue(result.toString(), result is ApiResult.Success)
        assertEquals(CheckoutPhase.CONFIRMED, db.orderImageDao().checkoutRecord(queued.orderId,queued.planId,account.owner)?.phase)
        assertFalse(file(queued,ImageType.ELDER_VERIFICATION).exists())
        File(context.filesDir,"photo-recovered-pid").writeText(Process.myPid().toString())
    }

    private inline fun <reified T> unused(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) {
        _, method, _ -> error("Unexpected test call: ${method.name}")
    } as T
}
