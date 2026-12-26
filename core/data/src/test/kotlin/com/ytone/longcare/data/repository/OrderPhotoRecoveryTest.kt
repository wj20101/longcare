package com.ytone.longcare.data.repository

import com.ytone.longcare.data.database.entity.CheckoutPhase
import com.ytone.longcare.data.database.entity.toModel
import com.ytone.longcare.data.database.MIGRATION_6_7
import com.ytone.longcare.data.database.MIGRATION_5_6
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.ytone.longcare.common.image.UnifiedImagePipeline
import com.ytone.longcare.common.image.orderCameraInputs
import com.ytone.longcare.data.database.LongCareDatabase
import com.ytone.longcare.data.database.MIGRATION_4_5
import com.ytone.longcare.data.database.entity.PhotoFileState
import com.ytone.longcare.data.database.entity.OrderEntityDb
import com.ytone.longcare.data.database.entity.OrderImageEntityDb
import com.ytone.longcare.domain.cos.repository.CosRepository
import com.ytone.longcare.domain.repository.PhotoLimitReached
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.domain.system.ServicePhotoConfigProvider
import com.ytone.longcare.model.*
import io.mockk.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], application=Application::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class OrderPhotoRecoveryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val name = "care-photo-recovery"
    private val session = MutableStateFlow(UserSessionSnapshot(4,User(userId=7,companyId=12,accountId=3)))
    private val sessions = mockk<UserSessionRepository> { every { sessionSnapshot } returns session }
    private val config = mockk<ServicePhotoConfigProvider> { coEvery { getMaxServicePhotoCount() } returns 1 }
    private val cos = mockk<CosRepository>()
    private val pipeline = UnifiedImagePipeline(app, Dispatchers.IO)
    private val order = OrderKey(42,7)
    private fun target(type:ImageType) = OrderPhotoTarget(order,type,"12:3:7")
    private lateinit var db: LongCareDatabase
    private lateinit var images: ImageRepository

    private fun open() {
        db = Room.databaseBuilder(app,LongCareDatabase::class.java,name).addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7).build()
        images = ImageRepository(db.orderImageDao(),pipeline,sessions,config,cos,Dispatchers.IO)
    }
    @Before fun setup() = runBlocking {
        app.deleteDatabase(name)
        open()
        db.orderDao().insertOrUpdate(OrderEntityDb(order.orderId,order.planId))
        Unit
    }
    @After fun cleanup() { db.close(); app.deleteDatabase(name) }

    private val jpeg by lazy {
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        java.io.ByteArrayOutputStream().use {
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it))
            bitmap.recycle()
            it.toByteArray()
        }
    }
    private fun publish(path:String) = File(path).also { it.parentFile!!.mkdirs(); it.writeBytes(jpeg) }

    @Test fun reservationPrecedesCaptureAndSurvivesBackReopenReplayAndLimits() = runBlocking {
        val input = target(ImageType.BEFORE_CARE)
        val uri = images.capture(input) { path ->
            val row = requireNotNull(db.orderImageDao().captureById(input.captureId, input.order.orderId, input.order.planId, input.owner))
            assertEquals(PhotoFileState.RESERVED, row.fileState)
            publish(path)
        }
        assertNotNull(uri)
        db.close(); open()
        val row = images.getImagesByOrderId(order).single()
        assertEquals(uri,row.localUri)
        assertEquals(uri,images.capture(input) { fail("Already published") })
        assertTrue(runCatching { images.capture(target(ImageType.BEFORE_CARE)) { fail("Over quota") } }.exceptionOrNull() is PhotoLimitReached)
        assertTrue(images.getImagesByOrderId(OrderKey(42,8)).isEmpty())
        session.value = UserSessionSnapshot(5, User(userId=8))
        assertTrue(images.getImagesByOrderId(order).isEmpty())
        assertTrue(runCatching { images.capture(input) { fail("Stale account") } }.exceptionOrNull() is CancellationException)
    }

    @Test fun unfiredShutterReleasesANewSlotButPreservesAnExistingRetake() = runBlocking {
        val photo = target(ImageType.CENTER_CARE)
        images.capture(photo) { markShutter(); cancelUnfiredShutter() }
        assertTrue(images.getImagesByOrderId(order).isEmpty())
        images.capture(photo) { markShutter() }
        val original = images.getImagesByOrderId(order).single()
        assertTrue(original.needsRetake)
        images.capture(photo) { markShutter(); cancelUnfiredShutter() }
        assertEquals(original.id, images.getImagesByOrderId(order).single { it.needsRetake }.id)
    }

    @Test fun interruptedWritesRecoverPublishedFilesAndPreserveEvidenceForRetake() = runBlocking {
        val kept = target(ImageType.CENTER_CARE)
        val dropped = target(ImageType.AFTER_CARE)
        for (input in listOf(kept,dropped)) {
            val output = pipeline.reservedWatermarkFile(input.captureId)
            db.orderImageDao().reserve(OrderImageEntityDb(orderId=42,imageType=input.type.value,
                localUri=android.net.Uri.fromFile(output).toString(),localPath=output.path,
                captureId=input.captureId,captureOwner=input.owner,capturePlanId=7,fileState=PhotoFileState.RESERVED),1)
            output.parentFile!!.mkdirs()
            File(output.parentFile,".${output.name}.tmp").writeText("partial")
            orderCameraInputs(app,output).also { it.mkdirs(); File(it,"raw.jpg").writeText("raw") }
            if (input==kept) publish(output.path)
        }
        db.close(); open()
        val rows = images.getImagesByOrderId(order).associateBy { it.captureId }
        assertFalse(requireNotNull(rows[kept.captureId]).needsRetake)
        assertTrue(requireNotNull(rows[dropped.captureId]).needsRetake)
        val original = pipeline.reservedWatermarkFile(dropped.captureId)
        assertTrue(File(original.parentFile, ".${original.name}.tmp").isFile)
        assertTrue(orderCameraInputs(app,original).exists())
        images.capture(target(ImageType.AFTER_CARE)) { path ->
            markShutter()
            publish(path)
        }
        assertEquals(2, images.getImagesByOrderId(order).size)
        assertTrue(original.isFile)
        assertFalse(orderCameraInputs(app,original).exists())
    }

    @Test fun cancellationAfterPublicationAndConcurrentQuotaCannotLoseOrDuplicateFile() = runBlocking {
        val first = target(ImageType.CENTER_CARE)
        val entered = CompletableDeferred<Unit>()
        val writer = launch { images.capture(first) { publish(it); entered.complete(Unit); awaitCancellation() } }
        entered.await()
        val second = async { runCatching { images.capture(target(ImageType.CENTER_CARE)) { fail("Quota") } } }
        writer.cancelAndJoin()
        assertTrue(second.await().exceptionOrNull() is PhotoLimitReached)
        assertEquals(first.captureId,images.getImagesByOrderId(order).single().captureId)
    }

    @Test fun verifiedStagingIsPublishedAndSameLengthCorruptionRequiresAnExplicitRetake() = runBlocking {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(jpeg).joinToString("") { "%02x".format(it) }
        val good = target(ImageType.BEFORE_CARE)
        val broken = target(ImageType.CENTER_CARE)
        for (capture in listOf(good, broken)) {
            val file = pipeline.reservedWatermarkFile(capture.captureId)
            val row = db.orderImageDao().reserve(OrderImageEntityDb(orderId=42, imageType=capture.type.value,
                localUri=android.net.Uri.fromFile(file).toString(), localPath=file.path, captureId=capture.captureId,
                captureOwner=capture.owner, capturePlanId=7, fileState=PhotoFileState.RESERVED), 1)
            assertEquals(1, db.orderImageDao().markShutter(row.id))
            assertEquals(1, db.orderImageDao().recordEncoding(row.id, jpeg.size.toLong(), digest))
            file.parentFile!!.mkdirs()
            val staged = File(file.parentFile, ".${file.name}.$digest.tmp")
            val bytes = jpeg.clone()
            if (capture == broken) bytes[bytes.lastIndex] = 0
            staged.outputStream().use { it.write(bytes); it.fd.sync() }
        }
        db.close(); open()
        repeat(2) { images.getImagesByOrderId(order) }
        assertArrayEquals(jpeg, pipeline.reservedWatermarkFile(good.captureId).readBytes())
        assertEquals(PhotoFileState.RETAKE, db.orderImageDao().captureById(broken.captureId,42,7,broken.owner)?.fileState)
        val held = pipeline.reservedWatermarkFile(broken.captureId)
        assertTrue(File(held.parentFile, ".${held.name}.$digest.tmp").isFile)
        assertNull(images.checkoutAccountIfReady(order))
    }

    @Test fun objectKeySurvivesLostCosReceiptAndUnknownElderBindingIsNeverReclaimed() = runBlocking {
        val input = target(ImageType.ELDER_VERIFICATION)
        images.capture(input) { publish(it) }
        assertTrue(images.getImagesByOrderId(order).isEmpty())
        val elder = requireNotNull(images.elderPhoto(order))
        val key = "12/private/service/${input.captureId}.jpg"
        coEvery { cos.photoObjectKey(any(),any(),4) } returns key
        coEvery { cos.uploadFile(any()) } throws java.io.IOException("lost COS receipt")
        assertTrue(runCatching { images.upload(elder) }.isFailure)
        assertEquals(key,db.orderImageDao().ownedPhoto(order.orderId, order.planId, input.owner, elder.id)?.objectKey)
        db.close(); open()
        coEvery { cos.getFileSize(key, 4) } returns jpeg.size.toLong()
        assertEquals(key,images.upload(requireNotNull(images.elderPhoto(order))))
        coVerify(exactly=1) { cos.uploadFile(any()) }
        assertTrue(images.queueBinding(elder, key, 4, true))
        images.startBinding(elder, 4)
        assertFalse(images.queueBinding(elder, key, 4, true))
        db.close(); open()
        assertEquals(ElderPhotoBinding.UNKNOWN,images.elderPhoto(order)?.binding)
        assertFalse(images.queueBinding(elder, key, 4, true))
        assertNull(images.checkoutAccountIfReady(order))
        assertEquals(elder.localUri,images.capture(target(ImageType.ELDER_VERIFICATION)) { fail("Unknown binding must retain original") })
        val retained = requireNotNull(images.elderPhoto(order))
        assertEquals(elder.id, retained.id)
        assertEquals(ElderPhotoBinding.UNKNOWN, retained.binding)
        assertEquals(key, retained.cloudKey)
        assertArrayEquals(jpeg, pipeline.reservedWatermarkFile(input.captureId).readBytes())
    }

    @Test fun recoveryUsesOriginalObjectWithANonDirectoryPrefix() = runBlocking {
        recoverCosKey("private/care_", "private/care_", alreadyUploaded = true)
    }

    @Test fun rotatedPrefixReusesAlreadyUploadedOriginalObject() = runBlocking {
        recoverCosKey("private/day1/", "private/day2/", alreadyUploaded = true)
    }

    @Test fun rotatedPrefixRetriesMissingObjectOnlyAtOriginalKey() = runBlocking {
        recoverCosKey("private/day1/", "private/day2/", alreadyUploaded = false)
    }

    private suspend fun recoverCosKey(firstPrefix: String, newPrefix: String, alreadyUploaded: Boolean) {
        val input = target(ImageType.BEFORE_CARE)
        images.capture(input) { publish(it) }
        val photo = images.getImagesByOrderId(order).single()
        var prefix = firstPrefix
        coEvery { cos.photoObjectKey(any(), any(), 4) } coAnswers { prefix + secondArg<String>() }
        coEvery { cos.uploadFile(any()) } throws java.io.IOException("lost first PUT receipt")
        assertTrue(runCatching { images.upload(photo) }.isFailure)
        val original = requireNotNull(db.orderImageDao().captureById(input.captureId, 42, 7, input.owner)?.objectKey)
        db.close(); open()
        prefix = newPrefix
        val reopened = images.getImagesByOrderId(order).single()
        coEvery { cos.getFileSize(original, 4) } throws java.io.IOException("HEAD unavailable")
        assertTrue(runCatching { images.upload(reopened) }.isFailure)
        assertNull(images.getImagesByOrderId(order).single().cloudKey)
        assertTrue(File(requireNotNull(photo.localPath)).isFile)
        coEvery { cos.getFileSize(original, 4) } returns if (alreadyUploaded) jpeg.size.toLong() else null
        coEvery { cos.uploadFile(any()) } coAnswers {
            assertEquals(original, firstArg<UploadParams>().key)
            CosUploadResult(success = true, key = original)
        }
        assertEquals(original, images.upload(reopened))
        assertEquals(original, images.getImagesByOrderId(order).single().cloudKey)
        coVerify(exactly = 1) { cos.photoObjectKey(any(), any(), 4) }
        coVerify(exactly = 2) { cos.getFileSize(original, 4) }
        coVerify(exactly = if (alreadyUploaded) 1 else 2) { cos.uploadFile(any()) }
    }

    @Test fun explicitRemovalCompletesAfterReopenAndDoesNotResurrectTheFile() = runBlocking {
        val input = target(ImageType.AFTER_CARE)
        images.capture(input) { publish(it) }
        val file = pipeline.reservedWatermarkFile(input.captureId)
        val id = requireNotNull(db.orderImageDao().captureById(input.captureId, input.order.orderId, input.order.planId, input.owner)).id
        assertEquals(1, db.orderImageDao().removeCarePhoto(order.orderId, order.planId, input.owner, id))
        db.close()
        open()
        assertTrue(images.getImagesByOrderId(order).isEmpty())
        assertFalse(file.exists())
        assertNull(db.orderImageDao().ownedPhoto(order.orderId, order.planId, input.owner, id))
    }

    @Test fun failedReservationCannotInvokeShutterOrLeaveAFile() = runBlocking {
        val input = target(ImageType.BEFORE_CARE).copy(order = OrderKey(123, 7))
        var calls = 0
        val failure = runCatching { images.capture(input) { calls++; publish(it) } }
        assertTrue(failure.isFailure)
        assertEquals(0, calls)
        assertFalse(pipeline.reservedWatermarkFile(input.captureId).exists())
    }

    @Test fun uploadCannotReportSuccessIfTheUserRemovedThePhotoDuringThePut() = runBlocking {
        val input = target(ImageType.CENTER_CARE)
        images.capture(input) { publish(it) }
        val row = images.getImagesByOrderId(order).single()
        val key = "12/private/service/${input.captureId}.jpg"
        coEvery { cos.photoObjectKey(any(), any(), 4) } returns key
        coEvery { cos.uploadFile(any()) } coAnswers {
            images.deleteImage(order, row.id)
            CosUploadResult(success = true, key = key)
        }
        assertTrue(runCatching { images.upload(row) }.exceptionOrNull() is IllegalStateException)
        assertNull(db.orderImageDao().ownedPhoto(row.orderId, requireNotNull(row.capturePlanId), requireNotNull(row.captureOwner), row.id))
    }

    private suspend fun uploaded(type: ImageType): OrderImageEntityDb {
        val input = target(type)
        images.capture(input) { publish(it) }
        val row = requireNotNull(db.orderImageDao().captureById(input.captureId, input.order.orderId, input.order.planId, input.owner))
        assertEquals(1, db.orderImageDao().updateUploadSuccess(order.orderId, order.planId, input.owner,
            row.id, ImageUploadStatus.SUCCESS.value, "key-${row.id}"))
        return row
    }

    @Test fun abandonedPreparationIsReleasedButAnInterruptedSendStaysBlockedAcrossRestart() = runBlocking {
        val before = uploaded(ImageType.BEFORE_CARE)
        uploaded(ImageType.AFTER_CARE)
        val account = requireNotNull(images.currentAccount())
        val first = (images.prepare(order, account) as CheckoutPreparation.Ready).checkout
        assertEquals(CheckoutPreparation.Pending(first.id), images.prepare(order, account))
        db.close(); open()
        val second = (images.prepare(order, account) as CheckoutPreparation.Ready).checkout
        assertNotEquals(first.id, second.id)
        images.startSending(second)
        db.close(); open()
        assertEquals(CheckoutPreparation.Unknown, images.prepare(order, account))
        assertEquals(CheckoutPhase.UNKNOWN,
            db.orderImageDao().checkoutRecord(order.orderId, order.planId, account.owner)?.phase)
        assertTrue(File(requireNotNull(before.localPath)).exists())
    }

    @Test fun receiptAndMemberTombstonesSurviveDeathBeforeFilesAreRemoved() = runBlocking {
        val before = uploaded(ImageType.BEFORE_CARE)
        val after = uploaded(ImageType.AFTER_CARE)
        val account = requireNotNull(images.currentAccount())
        val checkout = (images.prepare(order, account) as CheckoutPreparation.Ready).checkout
        images.startSending(checkout)
        db.orderImageDao().acknowledge(checkout, 14)
        assertTrue(File(requireNotNull(before.localPath)).isFile)
        db.close(); open()
        assertEquals(CheckoutPreparation.Confirmed(14), images.existing(order, account))
        assertEquals(CheckoutPreparation.Confirmed(14), images.prepare(order, account))
        for (row in listOf(before, after)) {
            assertNull(db.orderImageDao().ownedPhoto(row.orderId, requireNotNull(row.capturePlanId), requireNotNull(row.captureOwner), row.id))
            assertFalse(File(requireNotNull(row.localPath)).exists())
        }
    }

    @Test fun captureAlreadyAtShutterBlocksConcurrentCheckoutUntilExplicitUpload() = runBlocking {
        uploaded(ImageType.BEFORE_CARE)
        uploaded(ImageType.AFTER_CARE)
        val input = target(ImageType.CENTER_CARE)
        val reserved = CompletableDeferred<Unit>()
        val finishCapture = CompletableDeferred<Unit>()
        val capture = launch {
            images.capture(input) { path ->
                reserved.complete(Unit)
                finishCapture.await()
                publish(path)
            }
        }
        reserved.await()
        val account = requireNotNull(images.currentAccount())
        assertNull(images.checkoutAccountIfReady(order))
        val checkout = async { images.prepare(order, account) }
        finishCapture.complete(Unit)
        capture.join()
        assertEquals(CheckoutPreparation.PhotosRequired, checkout.await())
        assertTrue(images.getImagesByOrderId(order).any { it.captureId == input.captureId })
    }

    @Test fun v4MigrationRetainsExistingPendingAndUploadedRows() = runBlocking {
        db.close(); app.deleteDatabase(name)
        val legacyFile = pipeline.reservedWatermarkFile(java.util.UUID.randomUUID().toString())
        publish(legacyFile.path)
        val schemaFile = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it,"app/schemas/com.ytone.longcare.data.database.LongCareDatabase/4.json") }.first(File::isFile)
        val exported = JSONObject(schemaFile.readText()).getJSONObject("database").getJSONArray("entities")
        SQLiteDatabase.openOrCreateDatabase(app.getDatabasePath(name),null).use { legacy ->
            for (i in 0 until exported.length()) {
                val entity = exported.getJSONObject(i)
                val table = entity.getString("tableName")
                fun sql(template:String) = legacy.execSQL(template.replace("${'$'}{TABLE_NAME}",table))
                sql(entity.getString("createSql"))
                val indexes=entity.getJSONArray("indices")
                for (j in 0 until indexes.length()) sql(indexes.getJSONObject(j).getString("createSql"))
            }
            legacy.execSQL("INSERT INTO orders(order_id,plan_id) VALUES(42,7)")
            legacy.execSQL("INSERT INTO order_images(id,order_id,image_type,local_uri,upload_status) VALUES(1,42,1,?,0)",
                arrayOf(android.net.Uri.fromFile(legacyFile).toString()))
            legacy.execSQL("INSERT INTO order_images(id,order_id,image_type,local_uri,upload_status,cloud_key) VALUES(2,42,3,'file:///sent.jpg',2,'old-key')")
            legacy.version=4
        }
        open()
        assertTrue(images.getImagesByOrderId(order).isEmpty())
        val other = User(userId = 99, companyId = 18)
        session.value = UserSessionSnapshot(5L, other)
        val otherPlan = OrderKey(order.orderId, 8)
        assertTrue(images.getImagesByOrderId(otherPlan).isEmpty())
        images.deleteImage(otherPlan, 1)
        db.openHelper.readableDatabase.query(
            "SELECT id,cloud_key FROM order_images WHERE order_id=42 AND capture_owner IS NULL AND capture_plan_id IS NULL ORDER BY id"
        ).use {
            assertEquals(2, it.count)
            assertTrue(it.moveToFirst())
            assertEquals(1L, it.getLong(0))
            assertTrue(it.moveToNext())
            assertEquals(2L, it.getLong(0))
            assertEquals("old-key", it.getString(1))
        }
        val unattributed = OrderImageEntityDb(id = 1, orderId = 42, imageType = 1,
            localUri = android.net.Uri.fromFile(legacyFile).toString()).toModel()
        assertTrue(runCatching { images.upload(unattributed) }.isFailure)
        coVerify(exactly = 0) { cos.uploadFile(any()) }
        assertArrayEquals(jpeg, legacyFile.readBytes())
        legacyFile.delete()
        assertEquals(7,db.openHelper.writableDatabase.version)
    }
}
