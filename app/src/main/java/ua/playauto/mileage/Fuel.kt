package ua.playauto

import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Currency

internal data class FuelCurrencyTotal(
    val currency: String,
    val milliliters: BigDecimal,
    val paidMinor: BigDecimal,
    val effectivePrice: BigDecimal
)

internal data class FuelSummary(
    val totalMilliliters: BigDecimal?,
    val currencies: List<FuelCurrencyTotal>
)

internal data class FuelMonth(val month: YearMonth, val mileage: MileagePeriod, val fuel: FuelSummary)

/** All financial arithmetic is decimal; only the presentation rounds calculated prices. */
internal object Fuel {
    // Android's Currency.getInstance may return an ICU fallback for unknown three-letter
    // strings, unlike the JVM. Validate against the platform's actual ISO currency set.
    private val currencyScales by lazy {
        Currency.getAvailableCurrencies().filter { it.defaultFractionDigits >= 0 }
            .associate { it.currencyCode to it.defaultFractionDigits }
    }

    fun currencyScale(code: String): Int {
        require(code.matches(Regex("[A-Z]{3}"))) { "Вкажіть трилітерний код валюти ISO (наприклад UAH)." }
        return requireNotNull(currencyScales[code]) { "Невідома валюта або вона не має визначеної мінімальної одиниці." }
    }

    fun parseFixed(text: String, scale: Int): Long {
        val value = text.trim().replace(',', '.')
        require(value.matches(Regex("[0-9]+(?:\\.[0-9]+)?"))) { "Вкажіть невід’ємне десяткове число." }
        return value.toBigDecimal().movePointRight(scale).longValueExact()
    }

    fun major(minor: BigDecimal, currency: String): BigDecimal = minor.movePointLeft(currencyScale(currency))

    fun summary(entries: List<FuelEntry>, zone: ZoneId, firstDay: LocalDate, lastDay: LocalDate): FuelSummary {
        require(firstDay <= lastDay)
        val start = firstDay.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = lastDay.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val selected = entries.filter { it.measuredAtUtc >= start && it.measuredAtUtc < end }
        return summarize(selected)
    }

    private fun summarize(entries: List<FuelEntry>): FuelSummary {
        if (entries.isEmpty()) return FuelSummary(null, emptyList())
        val currencies = entries.groupBy { it.currency }.toSortedMap().map { (currency, rows) ->
            val volume = rows.fold(BigDecimal.ZERO) { total, row -> total + BigDecimal.valueOf(row.milliliters) }
            val paid = rows.fold(BigDecimal.ZERO) { total, row -> total + BigDecimal.valueOf(row.paidMinor) }
            // paidMinor is the actual payment, already net of discounts/bonuses.
            FuelCurrencyTotal(currency, volume, paid,
                major(paid, currency).multiply(BigDecimal.valueOf(1000)).divide(volume, MathContext.DECIMAL128))
        }
        return FuelSummary(currencies.fold(BigDecimal.ZERO) { total, row -> total + row.milliliters }, currencies)
    }

    /** Every bucket is clipped to the selected inclusive day range, including edge months. */
    fun months(readings: List<OdometerReading>, entries: List<FuelEntry>, zone: ZoneId,
               firstDay: LocalDate, lastDay: LocalDate): List<FuelMonth> =
        months(Mileage.Timeline(readings), entries, zone, firstDay, lastDay)

    fun months(mileage: Mileage.Timeline, entries: List<FuelEntry>, zone: ZoneId,
               firstDay: LocalDate, lastDay: LocalDate): List<FuelMonth> {
        require(firstDay <= lastDay)
        val start = firstDay.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = lastDay.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val grouped = entries.filter { it.measuredAtUtc >= start && it.measuredAtUtc < end }
            .groupBy { YearMonth.from(java.time.Instant.ofEpochMilli(it.measuredAtUtc).atZone(zone)) }
        val first = YearMonth.from(firstDay)
        val last = YearMonth.from(lastDay)
        return generateSequence(first) { if (it < last) it.plusMonths(1) else null }.map { month ->
            val period = mileage.period(zone, maxOf(firstDay, month.atDay(1)), minOf(lastDay, month.atEndOfMonth()))
            FuelMonth(month, period, summarize(grouped[month].orEmpty()))
        }.toList()
    }
}
