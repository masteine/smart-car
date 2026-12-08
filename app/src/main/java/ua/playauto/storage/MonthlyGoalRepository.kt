package ua.playauto

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.time.YearMonth

/** A local calendar month and fixed-scale limits for a single vehicle and currency. */
@Entity(
    primaryKeys = ["vehicleId", "monthEpochDay"],
    foreignKeys = [ForeignKey(entity = Vehicle::class, parentColumns = ["id"], childColumns = ["vehicleId"])]
)
internal data class MonthlyGoal(
    val vehicleId: Long = ACTIVE_VEHICLE_ID,
    val monthEpochDay: Long,
    val currency: String,
    val mileageLimitMeters: Long? = null,
    val fuelBudgetMinor: Long? = null,
    val maintenanceBudgetMinor: Long? = null,
    val totalBudgetMinor: Long? = null,
    val consumptionMillilitersPer100Km: Long? = null,
    val priceMillisPerLiter: Long? = null
)

@Dao
internal interface MonthlyGoalDao {
    @Query("SELECT * FROM MonthlyGoal WHERE vehicleId = :vehicleId ORDER BY monthEpochDay DESC")
    fun goals(vehicleId: Long): Flow<List<MonthlyGoal>>

    @Query("SELECT * FROM MonthlyGoal WHERE vehicleId = :vehicleId AND monthEpochDay = :monthEpochDay")
    suspend fun find(vehicleId: Long, monthEpochDay: Long): MonthlyGoal?

    @Upsert
    suspend fun upsert(goal: MonthlyGoal)

    @Query("DELETE FROM MonthlyGoal WHERE vehicleId = :vehicleId AND monthEpochDay = :monthEpochDay")
    suspend fun delete(vehicleId: Long, monthEpochDay: Long)
}

internal class MonthlyGoalRepository(private val db: TripDatabase) {
    private val dao = db.goals()

    fun goals(): Flow<List<MonthlyGoal>> = dao.goals(ACTIVE_VEHICLE_ID)

    suspend fun save(goal: MonthlyGoal, expected: MonthlyGoal? = null) {
        require(goal.vehicleId == ACTIVE_VEHICLE_ID) { "Оберіть активне авто." }
        val day = goal.monthEpochDay
        require(day in firstMonth..lastMonth && LocalDate.ofEpochDay(day).dayOfMonth == 1) {
            "Оберіть дійсний місяць у форматі РРРР-ММ."
        }
        Fuel.currencyScale(goal.currency)
        val configured = listOfNotNull(goal.mileageLimitMeters, goal.fuelBudgetMinor, goal.maintenanceBudgetMinor,
            goal.totalBudgetMinor, goal.consumptionMillilitersPer100Km, goal.priceMillisPerLiter)
        require(configured.isNotEmpty()) { "Вкажіть хоча б одне значення." }
        require(configured.all { it >= 0 }) { "Вкажіть невід’ємні значення." }
        db.profileTransaction {
            require(dao.find(ACTIVE_VEHICLE_ID, day) == expected) { "Цілі змінилися. Відкрийте їх ще раз." }
            dao.upsert(goal)
        }
    }

    suspend fun delete(month: YearMonth, expected: MonthlyGoal? = null) {
        val day = month.atDay(1).toEpochDay()
        db.profileTransaction {
            require(expected == null || dao.find(ACTIVE_VEHICLE_ID, day) == expected) {
                "Цілі змінилися. Відкрийте їх ще раз."
            }
            dao.delete(ACTIVE_VEHICLE_ID, day)
        }
    }

    private companion object {
        val firstMonth = LocalDate.of(1, 1, 1).toEpochDay()
        val lastMonth = LocalDate.of(9999, 12, 1).toEpochDay()
    }
}
