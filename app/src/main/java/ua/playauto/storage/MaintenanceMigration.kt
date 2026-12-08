package ua.playauto

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal fun createAttachmentOwnerGuards(db: SupportSQLiteDatabase) {
    for ((trigger, operation) in listOf("insert" to "INSERT", "update" to "UPDATE")) {
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS attachment_owner_$trigger BEFORE $operation ON Attachment
            WHEN NEW.draftKind NOT IN ('fuel', 'maintenance')
                OR (NEW.fuelEntryId IS NOT NULL AND (NEW.maintenanceEntryId IS NOT NULL OR NEW.draftKind != 'fuel'))
                OR (NEW.maintenanceEntryId IS NOT NULL AND NEW.draftKind != 'maintenance')
            BEGIN SELECT RAISE(ABORT, 'Invalid attachment owner'); END""")
    }
}

internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS MaintenanceEntry (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, vehicleId INTEGER NOT NULL,
            performedEpochDay INTEGER NOT NULL, odometerMeters INTEGER NOT NULL, category TEXT NOT NULL,
            title TEXT NOT NULL, laborMinor INTEGER NOT NULL, currency TEXT NOT NULL,
            station TEXT NOT NULL, comment TEXT NOT NULL, totalMinor INTEGER NOT NULL,
            FOREIGN KEY(vehicleId) REFERENCES Vehicle(id) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
        db.execSQL("CREATE INDEX index_MaintenanceEntry_vehicleId_performedEpochDay ON MaintenanceEntry(vehicleId, performedEpochDay)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS MaintenancePart (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, maintenanceEntryId INTEGER NOT NULL,
            name TEXT NOT NULL, manufacturer TEXT NOT NULL, costMinor INTEGER NOT NULL,
            FOREIGN KEY(maintenanceEntryId) REFERENCES MaintenanceEntry(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX index_MaintenancePart_maintenanceEntryId ON MaintenancePart(maintenanceEntryId)")
        // Additive changes keep every M3 receipt and its UUID intact. M3 only wrote fuel drafts.
        db.execSQL("ALTER TABLE Attachment ADD COLUMN maintenanceEntryId INTEGER REFERENCES MaintenanceEntry(id) ON UPDATE NO ACTION ON DELETE CASCADE")
        db.execSQL("ALTER TABLE Attachment ADD COLUMN draftKind TEXT NOT NULL DEFAULT 'fuel'")
        db.execSQL("CREATE INDEX index_Attachment_maintenanceEntryId ON Attachment(maintenanceEntryId)")
        createAttachmentOwnerGuards(db)
        createReminderTable(db)
    }
}
