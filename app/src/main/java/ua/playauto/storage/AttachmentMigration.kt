package ua.playauto

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS Attachment (
            id TEXT NOT NULL PRIMARY KEY, sha256 TEXT NOT NULL, mimeType TEXT NOT NULL,
            byteCount INTEGER NOT NULL, width INTEGER, height INTEGER, createdAtUtc INTEGER NOT NULL,
            fuelEntryId INTEGER,
            FOREIGN KEY(fuelEntryId) REFERENCES FuelEntry(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE UNIQUE INDEX index_Attachment_fuelEntryId ON Attachment(fuelEntryId)")
        db.execSQL("CREATE INDEX index_Attachment_sha256 ON Attachment(sha256)")
    }
}
