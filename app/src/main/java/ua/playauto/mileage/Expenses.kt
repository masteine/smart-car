package ua.playauto

import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate

internal data class ExpenseCurrency(
    val currency: String,
    val fuelMinor: BigDecimal?,
    val maintenanceMinor: BigDecimal?,
    val categoriesMinor: Map<MaintenanceCategory, BigDecimal>,
    val totalMinor: BigDecimal,
    val perKilometer: BigDecimal?
)

/** Each maintenance record contributes its authoritative total once, irrespective of part count. */
internal object Expenses {
    fun summary(fuel: FuelSummary, maintenance: List<MaintenanceEntry>,
                first: LocalDate, last: LocalDate, mileage: MileagePeriod): List<ExpenseCurrency> {
        require(first <= last)
        val days = first.toEpochDay()..last.toEpochDay()
        val selected = maintenance.filter { it.performedEpochDay in days }
            .groupBy { it.currency }
        val fuelByCurrency = fuel.currencies.associateBy { it.currency }
        return (fuelByCurrency.keys + selected.keys).sorted().map { currency ->
            val categories = selected[currency].orEmpty().groupBy { it.category }.toSortedMap().mapValues { (_, rows) ->
                rows.fold(BigDecimal.ZERO) { acc, entry -> acc + BigDecimal.valueOf(entry.totalMinor) }
            }
            val service = if (categories.isEmpty()) null else categories.values.fold(BigDecimal.ZERO, BigDecimal::add)
            val paid = fuelByCurrency[currency]?.paidMinor
            val total = (paid ?: BigDecimal.ZERO) + (service ?: BigDecimal.ZERO)
            // Do not divide a full period of expenses by only a fraction of its distance.
            val distance = mileage.meters?.takeIf { mileage.fullyCovered && it.signum() > 0 }
            val cost = distance?.let { Fuel.major(total, currency).multiply(BigDecimal.valueOf(1000))
                .divide(it, MathContext.DECIMAL128) }
            ExpenseCurrency(currency, paid, service, categories, total, cost)
        }
    }
}
