package ua.playauto

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // Additive migration; the existing trip, vehicle and odometer tables are untouched.
        db.execSQL("""CREATE TABLE IF NOT EXISTS FuelEntry (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, vehicleId INTEGER NOT NULL,
            measuredAtUtc INTEGER NOT NULL, station TEXT NOT NULL, fuelType TEXT NOT NULL,
            milliliters INTEGER NOT NULL, nominalPriceMillis INTEGER NOT NULL,
            paidMinor INTEGER NOT NULL, discountMinor INTEGER NOT NULL, currency TEXT NOT NULL,
            odometerMeters INTEGER, odometerReadingId INTEGER, fullTank INTEGER NOT NULL, comment TEXT NOT NULL,
            FOREIGN KEY(vehicleId) REFERENCES Vehicle(id) ON UPDATE NO ACTION ON DELETE NO ACTION,
            FOREIGN KEY(odometerReadingId) REFERENCES OdometerReading(id) ON UPDATE NO ACTION ON DELETE SET NULL)""")
        db.execSQL("CREATE INDEX index_FuelEntry_vehicleId_measuredAtUtc ON FuelEntry(vehicleId, measuredAtUtc)")
        db.execSQL("CREATE INDEX index_FuelEntry_odometerReadingId ON FuelEntry(odometerReadingId)")
    }
}
