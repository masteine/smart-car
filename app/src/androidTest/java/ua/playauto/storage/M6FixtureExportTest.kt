package ua.playauto

import androidx.room.RoomDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.YearMonth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in M7 seed, exported from historical Room and never from the profile's own trips.db. */
@RunWith(AndroidJUnit4::class)
class M6FixtureExportTest {
    @Test fun exportM6(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("m6Fixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val export = File(context.noBackupFilesDir, "m6-export")
        val name = "m6-export.db"
        val source = context.getDatabasePath(name)
        check(!export.exists() && !source.exists()) { "Use a fresh isolated test profile for fixture export" }
        check(export.mkdir())
        var exported = false
        try {
            instrumentation.context.assets.copyMonthlyGoalSource(source, File(export, "attachments"))
            val db = TripDatabase.builder(context, name).setJournalMode(RoomDatabase.JournalMode.TRUNCATE).build()
            try {
                val goals = MonthlyGoalRepository(db)
                val january = MonthlyGoal(monthEpochDay = YearMonth.of(2026, 1).atDay(1).toEpochDay(), currency = "UAH",
                    mileageLimitMeters = 500_000, fuelBudgetMinor = 300_000, maintenanceBudgetMinor = 250_000,
                    totalBudgetMinor = 500_000, consumptionMillilitersPer100Km = 8_000, priceMillisPerLiter = 79_000)
                val february = MonthlyGoal(monthEpochDay = YearMonth.of(2026, 2).atDay(1).toEpochDay(), currency = "USD",
                    mileageLimitMeters = 0, fuelBudgetMinor = 12_500, totalBudgetMinor = 20_000, priceMillisPerLiter = 1_450)
                goals.save(january)
                goals.save(february)
                assertEquals(listOf(february, january), goals.goals().first())
                assertEquals(0, db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count })
            } finally {
                db.close()
            }
            source.copyTo(File(export, "trips.db"))
            exported = true
        } finally {
            context.deleteDatabase(name)
            if (!exported) export.deleteRecursively()
        }
    }
}
