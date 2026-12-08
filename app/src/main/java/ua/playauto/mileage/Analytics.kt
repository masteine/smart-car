package ua.playauto

import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal enum class StatisticsFilter(val label: String) {
    CURRENT("Цей місяць"),
    PREVIOUS("Минулий місяць"),
    CUSTOM("Вибрати період"),
    LAST_THREE("Останні 3 місяці"),
    LAST_SIX("Останні 6 місяців"),
    YEAR("Поточний рік"),
    ALL("Весь період")
}

internal data class AnalyticsRange(val first: LocalDate, val last: LocalDate) {
    init { require(first <= last) }
}

internal data class AnalyticsSlice(
    val range: AnalyticsRange,
    val mileage: MileagePeriod,
    val fuel: FuelSummary,
    val expenses: List<ExpenseCurrency>
)

internal data class AnalyticsMonth(val month: YearMonth, val slice: AnalyticsSlice, val partial: Boolean)

internal data class AnnualReport(
    val year: Int,
    val range: AnalyticsRange,
    val months: List<AnalyticsMonth>,
    val totals: List<ExpenseCurrency>
)

internal data class ExpenseAverage(
    val currency: String,
    val firstMonth: YearMonth,
    val lastMonth: YearMonth,
    val months: Int,
    val fuelMinor: BigDecimal,
    val maintenanceMinor: BigDecimal,
    val totalMinor: BigDecimal
)

internal data class ComparableMonths(
    val current: AnalyticsSlice,
    val previous: AnalyticsSlice
)

internal data class SpendingForecast(
    val completedDays: Int,
    val observed: AnalyticsRange?,
    val monthLength: Int,
    val totalsMinor: Map<String, BigDecimal>
)

internal data class AnalyticsSnapshot(
    val overview: MileageReport,
    val selected: AnalyticsSlice,
    val months: List<AnalyticsMonth>,
    val expensesAverage: List<ExpenseAverage>,
    val consumption: FuelConsumption,
    val trips: TripPeriod,
    val comparison: ComparableMonths?,
    val goalMileageBaseline: MileageReport,
    val goalExpenseBaseline: List<ExpenseAverage>,
    val spendingForecast: SpendingForecast
)

/** The inputs belong to one vehicle. Every slice is inclusive in its reporting zone. */
internal class VehicleAnalytics(
    private val zone: ZoneId,
    private val today: LocalDate,
    private val readings: List<OdometerReading>,
    private val fuel: List<FuelEntry>,
    private val maintenance: List<MaintenanceEntry>,
    private val trips: List<TripMetrics>
) {
    private val month = YearMonth.from(today)
    private val timeline = Mileage.Timeline(readings, trips)
    private val maintenanceMonths = maintenance.groupBy { YearMonth.from(LocalDate.ofEpochDay(it.performedEpochDay)) }
    private val financialDates = buildList {
        fuel.forEach { add(it.currency to day(it.measuredAtUtc)) }
        maintenance.forEach { add(it.currency to LocalDate.ofEpochDay(it.performedEpochDay)) }
    }
    private val firstExpenseDates = financialDates.groupingBy { it.first }.fold(
        { _, entry -> entry.second },
        { _, first, entry -> minOf(first, entry.second) }
    )

    fun range(filter: StatisticsFilter, custom: Pair<LocalDate, LocalDate>? = null): AnalyticsRange = when (filter) {
        StatisticsFilter.CURRENT -> AnalyticsRange(month.atDay(1), today)
        StatisticsFilter.PREVIOUS -> month.minusMonths(1).let { AnalyticsRange(it.atDay(1), it.atEndOfMonth()) }
        StatisticsFilter.LAST_THREE -> AnalyticsRange(month.minusMonths(2).atDay(1), today)
        StatisticsFilter.LAST_SIX -> AnalyticsRange(month.minusMonths(5).atDay(1), today)
        StatisticsFilter.YEAR -> AnalyticsRange(today.withDayOfYear(1), today)
        StatisticsFilter.ALL -> AnalyticsRange(firstHistoryDay(), today)
        StatisticsFilter.CUSTOM -> custom?.let {
            AnalyticsRange(minOf(today, it.first), minOf(today, it.second))
        } ?: AnalyticsRange(month.atDay(1), today)
    }

    fun snapshot(range: AnalyticsRange): AnalyticsSnapshot {
        val overview = timeline.report(zone, today)
        val goalMonth = YearMonth.from(range.last)
        val goalFirstDay = goalMonth.atDay(1)
        val historicalAverages = firstExpenseDates.values.minOrNull()?.takeIf { it < goalFirstDay }?.let {
            val last = goalFirstDay.minusDays(1)
            averageExpenses(AnalyticsRange(it, last))
        }.orEmpty()
        val months = months(range)
        return AnalyticsSnapshot(
            overview, slice(range), months, averageExpenses(range, months),
            FuelConsumption.measure(fuel, readings, zone, range),
            TripAnalytics.period(trips, zone, range.first, range.last), comparison(),
            if (goalMonth == month) overview else timeline.report(zone, goalFirstDay),
            historicalAverages, spendingForecast()
        )
    }

    fun annual(year: Int): AnnualReport {
        require(year in 1..today.year)
        val first = LocalDate.of(year, 1, 1)
        val range = AnalyticsRange(first, if (year == today.year) today else first.withDayOfYear(first.lengthOfYear()))
        return AnnualReport(year, range, months(range), slice(range).expenses)
    }

    private fun firstHistoryDay(): LocalDate = minOf(
        readings.minOfOrNull { day(it.measuredAtUtc) } ?: today,
        trips.minOfOrNull { day(it.startedAtUtc) } ?: today,
        firstExpenseDates.values.minOrNull() ?: today,
        today
    )

    private fun day(timestamp: Long) = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()

    private fun slice(range: AnalyticsRange): AnalyticsSlice {
        val mileage = timeline.period(zone, range.first, range.last)
        val purchases = Fuel.summary(fuel, zone, range.first, range.last)
        return AnalyticsSlice(range, mileage, purchases,
            Expenses.summary(purchases, maintenance, range.first, range.last, mileage))
    }

    private fun months(range: AnalyticsRange): List<AnalyticsMonth> =
        Fuel.months(timeline, fuel, zone, range.first, range.last).map { bucket ->
            val clipped = AnalyticsRange(maxOf(range.first, bucket.month.atDay(1)), minOf(range.last, bucket.month.atEndOfMonth()))
            val expenses = Expenses.summary(bucket.fuel, maintenanceMonths[bucket.month].orEmpty(),
                clipped.first, clipped.last, bucket.mileage)
            val partial = bucket.month == month || clipped.first != bucket.month.atDay(1) ||
                clipped.last != bucket.month.atEndOfMonth()
            AnalyticsMonth(bucket.month, AnalyticsSlice(clipped, bucket.mileage, bucket.fuel, expenses), partial)
        }

    private fun averageExpenses(range: AnalyticsRange, buckets: List<AnalyticsMonth>? = null): List<ExpenseAverage> {
        val firstSelected = fullMonthStartingOnOrAfter(range.first)
        val lastSelected = minOf(month.minusMonths(1), YearMonth.from(range.last).let {
            if (range.last == it.atEndOfMonth()) it else it.minusMonths(1)
        })
        if (firstSelected > lastSelected) return emptyList()
        val months = buckets ?: months(AnalyticsRange(firstSelected.atDay(1), lastSelected.atEndOfMonth()))
        return firstExpenseDates.toSortedMap().mapNotNull { (currency, firstRecorded) ->
            val first = maxOf(firstSelected, fullMonthStartingOnOrAfter(firstRecorded))
            if (first > lastSelected) return@mapNotNull null
            val values = months.asSequence().filter { it.month in first..lastSelected }
                .mapNotNull { bucket -> bucket.slice.expenses.firstOrNull { it.currency == currency } }.toList()
            val count = ChronoUnit.MONTHS.between(first, lastSelected) + 1
            val divisor = BigDecimal.valueOf(count)
            ExpenseAverage(currency, first, lastSelected, count.toInt(),
                values.mapNotNull { it.fuelMinor }.sumDecimal().divide(divisor, MathContext.DECIMAL128),
                values.mapNotNull { it.maintenanceMinor }.sumDecimal().divide(divisor, MathContext.DECIMAL128),
                values.map { it.totalMinor }.sumDecimal().divide(divisor, MathContext.DECIMAL128))
        }
    }

    private fun fullMonthStartingOnOrAfter(day: LocalDate) = YearMonth.from(day).let {
        if (day.dayOfMonth == 1) it else it.plusMonths(1)
    }

    private fun comparison(): ComparableMonths? {
        val prior = month.minusMonths(1)
        val days = minOf(today.dayOfMonth - 1, prior.lengthOfMonth())
        if (days == 0) return null
        return ComparableMonths(
            slice(AnalyticsRange(month.atDay(1), month.atDay(days))),
            slice(AnalyticsRange(prior.atDay(1), prior.atDay(days)))
        )
    }

    private fun spendingForecast(): SpendingForecast {
        val completed = today.dayOfMonth - 1
        val observed = if (completed > 0) AnalyticsRange(month.atDay(1), today.minusDays(1)) else null
        val amounts = if (completed >= 7 && observed != null) {
            slice(observed).expenses.associate { it.currency to projectSpending(it.totalMinor, completed, month.lengthOfMonth()) }
        } else emptyMap()
        return SpendingForecast(completed, observed, month.lengthOfMonth(), amounts)
    }
}

private fun projectSpending(totalMinor: BigDecimal, completedDays: Int, monthLength: Int): BigDecimal =
    totalMinor.multiply(BigDecimal.valueOf(monthLength.toLong()))
        .divide(BigDecimal.valueOf(completedDays.toLong()), MathContext.DECIMAL128)

internal fun projectedFuelSavings(baselineMeters: BigDecimal?, goal: MonthlyGoal?): BigDecimal? {
    val baseline = baselineMeters ?: return null
    val limit = goal?.mileageLimitMeters ?: return null
    val consumption = goal.consumptionMillilitersPer100Km ?: return null
    val price = goal.priceMillisPerLiter ?: return null
    return (baseline - BigDecimal.valueOf(limit)).max(BigDecimal.ZERO)
        .multiply(BigDecimal.valueOf(consumption)).multiply(BigDecimal.valueOf(price))
        .movePointLeft(11) // meters to km, mL to L, price scale of 3, and per 100 km
}

private fun List<BigDecimal>.sumDecimal() = fold(BigDecimal.ZERO, BigDecimal::add)
