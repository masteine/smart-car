package ua.playauto

import android.widget.LinearLayout

private const val NO_DATA = "Немає даних"

internal fun MainActivity.tripMetricRows(parent: LinearLayout, metrics: TripMetrics) {
    summaryRow(parent, "Відстань за швидкістю", metrics.distanceMeters?.let(::kilometers) ?: NO_DATA)
    coverageRow(parent, "Швидкість", metrics.speedCoverage)
    summaryRow(parent, "Середня швидкість", metrics.averageKmh?.let { "${decimal(it, 1)} км/год" } ?: NO_DATA)
    summaryRow(parent, "Максимальна швидкість", metrics.maxKmh?.let { "${number(it)} км/год" } ?: NO_DATA)
    summaryRow(parent, "Час роботи двигуна", metrics.engineMs?.let(::metricDuration) ?: NO_DATA)
    coverageRow(parent, "Оберти", metrics.engineCoverage)
    summaryRow(parent, "Холостий хід", metrics.idleMs?.let(::metricDuration) ?: NO_DATA)
    coverageRow(parent, "Оберти й швидкість", metrics.idleCoverage)
    summaryRow(parent, "Початкова температура рідини", metrics.initialCoolantC?.let { "${number(it)} °C" } ?: NO_DATA)
    summaryRow(parent, "Холодний запуск", classification(metrics.coldStart))
    summaryRow(parent, "Коротка поїздка", classification(metrics.shortTrip))
}

internal fun MainActivity.tripPeriodRows(parent: LinearLayout, trips: TripPeriod) {
    mileageSection(parent, "Поїздки за період")
    summaryRow(parent, "Завершені й перервані поїздки", trips.count.toString())
    summaryRow(parent, "Середня відома відстань", trips.averageDistanceMeters?.let(::kilometers) ?: NO_DATA)
    if (trips.count > 0) text(parent, "Поїздок з відстанню · ${trips.tripsWithDistance} із ${trips.count}", 13, mist)
    coverageRow(parent, "Швидкість", trips.speedCoverage)
    summaryRow(parent, "Короткі поїздки", classifiedCount(trips.shortTrips, trips.tripsWithShortClassification, trips.count))
    summaryRow(parent, "Холодні запуски", classifiedCount(trips.coldStarts, trips.tripsWithStartClassification, trips.count))
    summaryRow(parent, "Мотогодини", trips.engineMs?.let(::metricDuration) ?: NO_DATA)
    coverageRow(parent, "Оберти", trips.engineCoverage)
}

private fun MainActivity.coverageRow(parent: LinearLayout, label: String, coverage: TripCoverage) {
    val value = when (coverage.status) {
        CoverageStatus.NONE -> "покриття відсутнє"
        CoverageStatus.FULL -> "повне покриття"
        CoverageStatus.PARTIAL -> "часткове покриття"
    }
    val span = if (coverage.durationMs > 0) " · ${metricDuration(coverage.coveredMs)} / ${metricDuration(coverage.durationMs)}" else ""
    text(parent, "$label · $value$span", 13, if (coverage.status == CoverageStatus.PARTIAL) amber else mist)
}

private fun classification(value: Boolean?): String = when (value) {
    true -> "Так"
    false -> "Ні"
    null -> "Невідомо"
}

private fun classifiedCount(yes: Int, known: Int, total: Int): String =
    if (known == 0) NO_DATA else "$yes · визначено $known із $total"

private fun metricDuration(ms: Long): String = duration(ms) +
    if (ms % 1000 == 0L) "" else String.format(ukrainian, ",%03d", ms % 1000)
