package ua.playauto

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.ZoneId

internal const val DEFAULT_VEHICLE_NAME = "Volkswagen Passat"

internal fun seedVehicle(db: SupportSQLiteDatabase) {
    db.execSQL("INSERT INTO Vehicle (id, name, zoneId) VALUES (?, ?, ?)",
        arrayOf(ACTIVE_VEHICLE_ID, DEFAULT_VEHICLE_NAME, ZoneId.systemDefault().id))
}

internal val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS Vehicle (id INTEGER NOT NULL PRIMARY KEY, name TEXT NOT NULL, zoneId TEXT NOT NULL)")
        seedVehicle(db)
        db.execSQL("""CREATE TABLE IF NOT EXISTS OdometerReading (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, vehicleId INTEGER NOT NULL,
            measuredAtUtc INTEGER NOT NULL, meters INTEGER NOT NULL, source TEXT NOT NULL,
            FOREIGN KEY(vehicleId) REFERENCES Vehicle(id) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
        db.execSQL("CREATE UNIQUE INDEX index_OdometerReading_vehicleId_measuredAtUtc ON OdometerReading(vehicleId, measuredAtUtc)")

        // A non-null REFERENCES column cannot be added with a non-null default while SQLite
        // enforces foreign keys. Stage all three tables before rebuilding; never cascade-delete
        // history or depend on foreign-key rewrites during ALTER TABLE RENAME on older Android.
        // Preserve AUTOINCREMENT high-water marks even when the highest IDs were deleted in v1.
        val sequences = db.query("SELECT name, seq FROM sqlite_sequence WHERE name IN ('Trip', 'TripEvent')").use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getLong(1)) }
        }
        val tables = listOf("Trip", "Sample", "TripEvent")
        for (table in tables) db.execSQL("CREATE TEMP TABLE m1_$table AS SELECT * FROM $table")
        for (table in tables.asReversed()) db.execSQL("DROP TABLE $table")
        db.execSQL("""CREATE TABLE Trip (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, startedAtUtc INTEGER NOT NULL,
            startSource TEXT NOT NULL, endedAtUtc INTEGER, durationMs INTEGER NOT NULL,
            status TEXT NOT NULL, endReason TEXT, openSlot INTEGER, rpm REAL, speed REAL, temp REAL,
            count INTEGER NOT NULL, gaps INTEGER NOT NULL, vehicleId INTEGER NOT NULL,
            FOREIGN KEY(vehicleId) REFERENCES Vehicle(id) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
        db.execSQL("CREATE UNIQUE INDEX index_Trip_openSlot ON Trip(openSlot)")
        db.execSQL("CREATE INDEX index_Trip_vehicleId ON Trip(vehicleId)")
        db.execSQL("""CREATE TABLE Sample (
            tripId INTEGER NOT NULL, sequence INTEGER NOT NULL, offsetMs INTEGER NOT NULL,
            pid TEXT NOT NULL, value REAL NOT NULL, unit TEXT NOT NULL, PRIMARY KEY(tripId, sequence),
            FOREIGN KEY(tripId) REFERENCES Trip(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("""CREATE TABLE TripEvent (
            tripId INTEGER NOT NULL, offsetMs INTEGER NOT NULL, kind TEXT NOT NULL, reason TEXT NOT NULL,
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            FOREIGN KEY(tripId) REFERENCES Trip(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX index_TripEvent_tripId ON TripEvent(tripId)")
        db.execSQL("""INSERT INTO Trip (id, startedAtUtc, startSource, endedAtUtc, durationMs, status,
             endReason, openSlot, rpm, speed, temp, count, gaps, vehicleId)
             SELECT id, startedAtUtc, startSource, endedAtUtc, durationMs, status, endReason,
             openSlot, rpm, speed, temp, count, gaps, ? FROM m1_Trip""", arrayOf(ACTIVE_VEHICLE_ID))
        db.execSQL("INSERT INTO Sample (tripId, sequence, offsetMs, pid, value, unit) SELECT tripId, sequence, offsetMs, pid, value, unit FROM m1_Sample")
        db.execSQL("INSERT INTO TripEvent (tripId, offsetMs, kind, reason, id) SELECT tripId, offsetMs, kind, reason, id FROM m1_TripEvent")
        for ((table, sequence) in sequences) {
            db.execSQL("UPDATE sqlite_sequence SET seq = max(seq, ?) WHERE name = ?", arrayOf(sequence, table))
            db.execSQL("INSERT INTO sqlite_sequence(name, seq) SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = ?)", arrayOf(table, sequence, table))
        }
        for (table in tables) db.execSQL("DROP TABLE m1_$table")
    }
}
