package com.ytone.longcare.di

import com.ytone.longcare.data.database.MIGRATION_6_7
import com.ytone.longcare.data.database.MIGRATION_5_6
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ytone.longcare.data.database.LongCareDatabase
import com.ytone.longcare.data.database.MIGRATION_4_5
import com.ytone.longcare.data.database.MIGRATION_3_4
import com.ytone.longcare.data.database.entity.OrderEntityDb
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LongCareDatabaseMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        LongCareDatabase::class.java,
    )

    @After
    fun cleanup() {
        DATABASE_NAMES.forEach(context::deleteDatabase)
    }

    @Test
    @Throws(IOException::class)
    fun oldVersionsAreCompletelyRebuiltAsCurrentVersion() {
        (1..2).forEach { version ->
            assertDestructiveRebuild(version, "longcare-destructive-v$version")
        }
    }

    @Test
    fun currentVersionDataSurvivesOrdinaryReopen() = runBlocking {
        val first = openDatabase(DATABASE_CURRENT)
        first.orderDao().insertOrUpdate(OrderEntityDb(orderId = 99L))
        first.close()

        val reopened = openDatabase(DATABASE_CURRENT)
        assertTrue(reopened.orderDao().exists(99L))
        reopened.close()
    }

    @Test
    fun version3MigrationPreservesProgressPhotosAndProjectSelectionWithoutInventingClockOrigin() = runBlocking {
        helper.createDatabase(DATABASE_V3, 3).apply {
            execSQL("INSERT INTO orders(order_id, plan_id, state) VALUES (42, 7, 1)")
            execSQL("INSERT INTO order_elder_info(order_id, elder_name) VALUES (42, 'Test elder')")
            execSQL("INSERT INTO order_local_states(order_id, local_status, local_start_timestamp, face_verification_completed, needs_sync) VALUES (42, 1, 1000, 1, 1)")
            execSQL("INSERT INTO order_projects(order_id, project_id, project_name, service_time, is_selected) VALUES (42, 9, 'Test project', 20, 1)")
            execSQL("INSERT INTO order_images(order_id, image_type, local_uri, upload_status) VALUES (42, 0, 'file:///pending.jpg', 0)")
            close()
        }

        // Validate the actual migration against Room's generated version 4 schema.
        helper.runMigrationsAndValidate(DATABASE_V3, 4, true, MIGRATION_3_4).close()
        val database = openDatabase(DATABASE_V3)
        try {
            assertEquals(7, requireNotNull(database.orderDao().getOrderById(42)).planId)
            val saved = requireNotNull(database.orderLocalStateDao().getByOrderId(42))
            assertEquals(1, saved.localStatus)
            assertEquals(1_000L, saved.localStartTimestamp)
            assertNull(saved.localStartElapsedRealtime)
            assertNull(saved.localStartBootCount)
            assertTrue(saved.faceVerificationCompleted)
            assertTrue(saved.needsSync)
            database.openHelper.readableDatabase.query("SELECT local_uri,upload_status FROM order_images WHERE order_id=42").use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals("file:///pending.jpg", it.getString(0))
                assertEquals(0, it.getInt(1))
            }
            assertEquals(listOf(9), database.orderProjectDao().getSelectedProjectIds(42))
            database.openHelper.readableDatabase.query("SELECT elder_name FROM order_elder_info WHERE order_id = 42").use {
                assertTrue(it.moveToFirst())
                assertEquals("Test elder", it.getString(0))
            }

            database.orderLocalStateDao().startService(42, 121_000L, 500L, 7)
            val recovered = requireNotNull(database.orderLocalStateDao().getByOrderId(42))
            assertEquals(1_000L, recovered.localStartTimestamp)
            assertNull(recovered.localStartElapsedRealtime)
            assertNull(recovered.localStartBootCount)
        } finally {
            database.close()
        }
    }

    private fun assertDestructiveRebuild(fromVersion: Int, name: String) {
        helper.createDatabase(name, fromVersion).apply {
            execSQL("CREATE TABLE IF NOT EXISTS legacy_sentinel(value TEXT NOT NULL)")
            execSQL("INSERT INTO legacy_sentinel(value) VALUES ('must be deleted')")
            execSQL("INSERT INTO orders(order_id) VALUES (123)")
            close()
        }

        val database = openDatabase(name)
        val sqlite = database.openHelper.writableDatabase
        assertEquals(LongCareDatabase.DATABASE_VERSION, sqlite.version)
        val tables = sqlite.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
        assertFalse("location outbox must not exist", "location_upload_outbox" in tables)
        assertFalse("legacy location table must not exist", "order_locations" in tables)
        assertFalse("dropAllTables must remove non-Room tables", "legacy_sentinel" in tables)
        val orderCount = sqlite.query("SELECT COUNT(*) FROM orders").use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }
        assertEquals(0, orderCount)
        database.close()
    }

    @Test
    fun version4PreservesPendingPhotosAndTheirCloudKeys() = runBlocking {
        helper.createDatabase(DATABASE_V4, 4).use { legacy ->
            legacy.execSQL("INSERT INTO orders(order_id, plan_id) VALUES (42, 7)")
            legacy.execSQL("INSERT INTO order_images(id, order_id, image_type, local_uri, upload_status) VALUES (2,42,1,'file:///pending.jpg',0)")
            legacy.execSQL("INSERT INTO order_images(id, order_id, image_type, local_uri, upload_status, cloud_key) VALUES (7,42,3,'file:///sent.jpg',2,'original-key')")
        }
        helper.runMigrationsAndValidate(DATABASE_V4, 7, true, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7).close()
        val db = openDatabase(DATABASE_V4)
        try {
            assertTrue(db.orderImageDao().careFiles(42, 7, "original-order").isEmpty())
            db.openHelper.readableDatabase.query(
                "SELECT id,cloud_key FROM order_images WHERE order_id=42 AND file_state='READY' AND capture_owner IS NULL ORDER BY id"
            ).use {
                assertEquals(2, it.count)
                assertTrue(it.moveToFirst())
                assertEquals(2L, it.getLong(0))
                assertTrue(it.moveToNext())
                assertEquals(7L, it.getLong(0))
                assertEquals("original-key", it.getString(1))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun version6PreservesReceiptsAndTreatsUnfinishedCapturesConservatively() {
        helper.createDatabase(DATABASE_V6, 6).use {
            it.execSQL("INSERT INTO orders(order_id, plan_id) VALUES (42,7)")
            it.execSQL("INSERT INTO order_images(order_id,image_type,local_uri,capture_owner,capture_plan_id,file_state) VALUES (42,2,'file:///mid.jpg','owner',7,'RESERVED')")
            it.execSQL("INSERT INTO order_images(order_id,image_type,local_uri,capture_owner,capture_plan_id,file_state,binding,object_key) VALUES (42,4,'file:///elder.jpg','owner',7,'READY','UNKNOWN','original')")
            it.execSQL("INSERT INTO photo_checkouts(id,owner,orderId,planId,photos,phase) VALUES ('attempt','owner',42,7,'[]','UNKNOWN')")
        }
        helper.runMigrationsAndValidate(DATABASE_V6, 7, true, MIGRATION_6_7).use {
            assertEquals("CAPTURING", it.query("SELECT file_state FROM order_images WHERE image_type=2").use { c -> c.moveToFirst(); c.getString(0) })
            assertEquals("UNKNOWN/original", it.query("SELECT binding||'/'||object_key FROM order_images WHERE image_type=4").use { c -> c.moveToFirst(); c.getString(0) })
            assertEquals("UNKNOWN", it.query("SELECT phase FROM photo_checkouts").use { c -> c.moveToFirst(); c.getString(0) })
        }
    }

    private fun openDatabase(name: String): LongCareDatabase =
        DatabaseModule.buildDatabase(context, name)

    private companion object {
        const val DATABASE_V3 = "longcare-destructive-v3"
        const val DATABASE_V4 = "longcare-retained-v4"
        const val DATABASE_V6 = "longcare-retained-v6"
        const val DATABASE_CURRENT = "longcare-current-version"
        val DATABASE_NAMES = (1..3).map { "longcare-destructive-v$it" } + DATABASE_CURRENT + DATABASE_V4 + DATABASE_V6
    }
}
