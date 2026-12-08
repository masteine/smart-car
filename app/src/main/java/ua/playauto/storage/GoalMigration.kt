package ua.playauto

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE MonthlyGoal (
            vehicleId INTEGER NOT NULL, monthEpochDay INTEGER NOT NULL, currency TEXT NOT NULL,
            mileageLimitMeters INTEGER, fuelBudgetMinor INTEGER, maintenanceBudgetMinor INTEGER,
            totalBudgetMinor INTEGER, consumptionMillilitersPer100Km INTEGER, priceMillisPerLiter INTEGER,
            PRIMARY KEY(vehicleId, monthEpochDay),
            FOREIGN KEY(vehicleId) REFERENCES Vehicle(id) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
    }
}
