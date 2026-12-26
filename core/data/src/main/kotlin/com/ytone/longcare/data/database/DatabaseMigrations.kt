package com.ytone.longcare.data.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Preserve active orders and pending photos; old starts have no trustworthy monotonic origin. */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE order_local_states ADD COLUMN local_start_elapsed_realtime INTEGER")
        db.execSQL("ALTER TABLE order_local_states ADD COLUMN local_start_boot_count INTEGER")
    }
}

/** Legacy rows keep their IDs, file ownership, upload state and cloud keys. */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE order_images ADD COLUMN capture_id TEXT")
        db.execSQL("ALTER TABLE order_images ADD COLUMN capture_owner TEXT")
        db.execSQL("ALTER TABLE order_images ADD COLUMN capture_plan_id INTEGER")
        db.execSQL("ALTER TABLE order_images ADD COLUMN file_state TEXT NOT NULL DEFAULT 'READY'")
        db.execSQL("ALTER TABLE order_images ADD COLUMN object_key TEXT")
        db.execSQL("ALTER TABLE order_images ADD COLUMN binding TEXT")
        db.execSQL("CREATE UNIQUE INDEX index_order_images_capture_id ON order_images(capture_id)")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE photo_checkouts (
            id TEXT NOT NULL PRIMARY KEY, owner TEXT NOT NULL, orderId INTEGER NOT NULL,
            planId INTEGER NOT NULL, photos TEXT NOT NULL, phase TEXT NOT NULL, minutes INTEGER)""")
        db.execSQL("CREATE UNIQUE INDEX index_photo_checkouts_owner_orderId_planId ON photo_checkouts(owner, orderId, planId)")
    }
}

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE order_images ADD COLUMN jpeg_size INTEGER")
        db.execSQL("ALTER TABLE order_images ADD COLUMN jpeg_sha256 TEXT")
        // v6 did not distinguish a pre-shutter reservation from a shutter already dispatched.
        db.execSQL("UPDATE order_images SET file_state='CAPTURING' WHERE file_state='RESERVED'")
    }
}
