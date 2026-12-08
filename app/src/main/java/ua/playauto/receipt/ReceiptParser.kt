package ua.playauto

import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import java.util.Currency
import java.util.Locale

/** An incomplete proposal, never a saved FuelEntry. Null means the field was not established. */
internal data class ReceiptDraft(
    val date: String? = null,
    val time: String? = null,
    val station: String? = null,
    val fuelType: String? = null,
    val liters: String? = null,
    val nominalPrice: String? = null,
    val paid: String? = null,
    val discount: String? = null,
    val currency: String? = null,
    val warnings: List<String> = emptyList(),
    val bonus: String? = null
)

/** Conservative receipt parsing: explicit labels first, ambiguous or missing values stay empty. */
internal object ReceiptParser {
    private val number = "[0-9]+(?: [0-9]{3})*(?:[.,][0-9]+)?"
    private val token = Regex("(?<![\\d.,])([+−-]?\\s*$number)(?![\\d.,])")
    private val literUnit = "(?:літр(?:ів|и|а)?|л(?:іт)?\\.?|liters?|litres?|l\\.?)"
    private val multiplication = Regex("($number)\\s*(?:$literUnit\\s*)?[xх×*]\\s*($number)", RegexOption.IGNORE_CASE)
    private val quantityUnit = Regex("($number)\\s*$literUnit(?![\\p{L}])", RegexOption.IGNORE_CASE)
    private val dateDmy = Regex("(?<!\\d)([0-9]{1,2})[./-]([0-9]{1,2})[./-]([0-9]{4})(?!\\d)")
    private val dateYmd = Regex("(?<!\\d)([0-9]{4})[./-]([0-9]{1,2})[./-]([0-9]{1,2})(?!\\d)")
    private val timePattern = Regex("(?<!\\d)([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))?(?!\\d)")
    private val networks = listOf(
        "OKKO" to "[OО0][KК][KК][OО0]",
        "WOG" to "(?:W[OО0]G|ВОГ)",
        "UPG" to "(?:U[PР][GГ]|ЮПГ)",
        "SOCAR" to "(?:[SС][OО0][CС][AА][RР]|СОКАР)",
        // In mixed Ukrainian/English OCR, БРСМ is often returned as Latin BPCM.
        "BRSM" to "[BВБ][RРP][SСC][MМ]"
    ).map { (name, expression) -> name to Regex("(?<![\\p{L}\\d])$expression(?![\\p{L}\\d])", RegexOption.IGNORE_CASE) }
    private val genericStation = Regex("^(?:азс|азк|station|gas station)\\s*[:–-]?\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val grade = Regex("(?<![\\p{L}\\d])(?:[aа]\\s*[-–]?\\s*|(?:бензин|petrol|gasoline)\\s+)(98|100|95|92|80)(?!\\d)", RegexOption.IGNORE_CASE)
    private val diesel = Regex("(?<![\\p{L}])(?:дп|дизел\\p{L}*|diesel|дт)(?![\\p{L}])", RegexOption.IGNORE_CASE)
    private val gas = Regex("(?<![\\p{L}])(?:lpg|газ|автогаз|пропан)(?![\\p{L}])", RegexOption.IGNORE_CASE)

    fun parse(text: String): ReceiptDraft {
        val lines = text.replace('\u00a0', ' ').replace('\u202f', ' ').replace('\u2007', ' ')
            .lineSequence().map { it.trim().replace(Regex("[ \\t]+"), " ") }.filter { it.isNotEmpty() }.toList()
        val fullText = lines.joinToString("\n")
        val warnings = mutableListOf<String>()
        val foundDates = dateDmy.findAll(fullText).mapNotNull { m ->
            runCatching { LocalDate.of(m.groupValues[3].toInt(), m.groupValues[2].toInt(), m.groupValues[1].toInt()) }.getOrNull()
        }.toList() + dateYmd.findAll(fullText).mapNotNull { m ->
            runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
        }.toList()
        val date = choose(foundDates, "дата", warnings)?.toString()
        val time = choose(timePattern.findAll(fullText).mapNotNull { m ->
            runCatching { LocalTime.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].ifBlank { "0" }.toInt()) }.getOrNull()
        }.toList(), "час", warnings)?.toString()
        val known = networks.filter { (_, pattern) -> pattern.containsMatchIn(fullText) }.map { it.first }
        val station = if (known.isNotEmpty()) choose(known, "АЗС", warnings) else choose(lines.mapNotNull {
            genericStation.find(it)?.groupValues?.get(1)?.trim()?.takeIf { name -> name.any(Char::isLetter) }
        }, "АЗС", warnings)
        val types = grade.findAll(fullText).map { "А-${it.groupValues[1]}" }.toList() +
            listOfNotNull("ДП".takeIf { diesel.containsMatchIn(fullText) }, "LPG".takeIf { gas.containsMatchIn(fullText) })
        val fuelType = choose(types, "тип пального", warnings)

        val products = lines.filterNot { it.has("зниж|discount|бонус|bonus|подат|пдв|vat|tax") }
            .flatMap { multiplication.findAll(it).toList() }.mapNotNull { match ->
                val first = decimal(match.groupValues[1]); val second = decimal(match.groupValues[2])
                if (first != null && second != null && first.signum() > 0 && second.signum() >= 0) first to second else null
            }
        val explicitLiters = amounts(lines, "(?:кількість|обсяг|об['’ʼ]єм|літри|quantity|volume|liters|litres)(?![\\p{L}])")
        val unitLiters = lines.filterNot { isPriceLine(it) || it.has("зниж|discount|бонус|bonus") }
            .flatMap { line -> quantityUnit.findAll(line).mapNotNull { decimal(it.groupValues[1]) }.toList() }
        val liters = chooseDecimal(explicitLiters.ifEmpty { unitLiters.ifEmpty { products.map { it.first } } }.filter { it.signum() > 0 }, "літри", warnings)
        val explicitPrice = amounts(lines, "(?:ціна\\s*(?:за\\s*(?:1\\s*)?$literUnit)?|price\\s*(?:per\\s*(?:1\\s*)?$literUnit)?|(?:грн|uah|₴|eur|€)\\s*/\\s*$literUnit)")
        val nominalPrice = chooseDecimal(explicitPrice.ifEmpty { products.map { it.second } }.filter { it.signum() >= 0 }, "номінальна ціна", warnings)

        val paidLabels = "(?:сплачено|оплачено|до сплати|сума оплати|paid|amount paid|amount due|to pay|total paid)"
        val totalLabels = "(?:всього|усього|разом|підсумок|загальна сума|сума чека|grand total|total|сума)"
        val nonPaid = "(?:без зниж|до зниж|до бонус|subtotal|sub-total|before discount|before bonus|(?:подат|пдв|vat|tax|зниж|discount|бонус|bonus|решта|здача|change|готівкою|cash tendered))"
        val explicitPaid = amounts(lines, paidLabels)
        val totals = amounts(lines.filterNot { it.has(nonPaid) || it.has("ціна|price|кількість|quantity") }, totalLabels)
        val paid = chooseDecimal(explicitPaid.ifEmpty { totals }.filter { it.signum() >= 0 }, "сплачена сума", warnings)
        val discount = chooseDecimal(amounts(lines.filterNot { it.has("без зниж|до зниж|після зниж|before discount|after discount|%") },
            "(?:знижка|знижки|сума знижки|discount|savings)").map { it.abs() }, "знижка", warnings)
        val bonus = chooseDecimal(amounts(lines.filterNot { it.has("нарах|баланс|залишок|earned|balance|points earned") },
            "(?:списано(?: бонусів)?|використано бонусів|оплата бонусами|бонуси|redeemed(?: points)?|bonus(?: used)?|points used)").map { it.abs() }, "бонуси", warnings)
        val currency = choose(currencies(fullText), "валюта", warnings)
        if (bonus != null) {
            warnings += "Бонуси: ${bonus.toPlainString()}. Перевірте, чи це грошова знижка, а не бали."
        }
        if (liters != null && nominalPrice != null && paid != null) {
            val gross = liters * nominalPrice
            val expected = gross - (discount ?: BigDecimal.ZERO)
            val scale = currency?.let { Currency.getInstance(it).defaultFractionDigits } ?: 2
            val tolerance = BigDecimal.valueOf(2).movePointLeft(scale)
            if ((expected - paid).abs() > tolerance) {
                if (bonus != null && (expected - bonus - paid).abs() <= tolerance) {
                    warnings += "Розрахунок збігається лише після врахування бонусів. Перевірте загальну знижку."
                } else {
                    warnings += "Розбіжність: літри × номінальна ціна − знижка не дорівнює сплаченій сумі."
                }
            }
        }
        val missing = listOf("дата" to date, "час" to time, "АЗС" to station, "тип пального" to fuelType,
            "літри" to liters, "номінальна ціна" to nominalPrice, "сплачена сума" to paid, "валюта" to currency)
            .filter { it.second == null }.map { it.first }
        if (missing.isNotEmpty()) warnings += "Не розпізнано або неоднозначно: ${missing.joinToString()}."
        return ReceiptDraft(date, time, station, fuelType, liters?.toPlainString(), nominalPrice?.toPlainString(),
            paid?.toPlainString(), discount?.toPlainString(), currency, warnings, bonus?.toPlainString())
    }

    private fun isPriceLine(line: String) = line.has("ціна|price|за літр|за 1\\s*л|per liter|per litre|грн\\s*/\\s*л|uah\\s*/\\s*l")
    private fun String.has(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(this)

    /** Prefer a number after the label; allow an adjacent standalone value on the next OCR line. */
    private fun amounts(lines: List<String>, labels: String): List<BigDecimal> {
        val label = Regex("(?<![\\p{L}])$labels(?![\\p{L}])", RegexOption.IGNORE_CASE)
        return lines.mapIndexedNotNull { index, line ->
            val match = label.find(line) ?: return@mapIndexedNotNull null
            val trailing = line.substring(match.range.last + 1)
            val numbers = token.findAll(trailing).mapNotNull { decimal(it.groupValues[1]) }.toList()
            if (numbers.isNotEmpty()) return@mapIndexedNotNull numbers.first()
            val next = lines.getOrNull(index + 1)?.trim() ?: return@mapIndexedNotNull null
            val standalone = Regex("^([+−-]?\\s*$number)\\s*(?:грн\\.?|UAH|EUR|USD|₴|€|\\$|$literUnit)?\\.?$", RegexOption.IGNORE_CASE)
            standalone.matchEntire(next)?.let { decimal(it.groupValues[1]) }
        }
    }

    private fun currencies(text: String): List<String> {
        val known = listOf("UAH" to "(?:грн\\.?|uah|₴|грив(?:ня|ень|ні))", "EUR" to "(?:eur|€)", "USD" to "usd", "PLN" to "(?:pln|zł)", "GBP" to "(?:gbp|£)")
        val result = known.filter { (_, pattern) -> text.has("(?<![\\p{L}])$pattern(?![\\p{L}])") }.map { it.first }
        val explicit = Regex("(?:валюта|currency)\\s*[:=-]?\\s*([A-Z]{3})(?![A-Z])", RegexOption.IGNORE_CASE)
        return result + explicit.findAll(text).map { it.groupValues[1].uppercase(Locale.ROOT) }.filter { code ->
            Currency.getAvailableCurrencies().any { it.currencyCode == code && it.defaultFractionDigits >= 0 }
        }.toList()
    }

    private fun decimal(value: String): BigDecimal? = value.replace(" ", "").replace('−', '-').replace(',', '.').toBigDecimalOrNull()?.stripTrailingZeros()

    private fun chooseDecimal(values: List<BigDecimal>, label: String, warnings: MutableList<String>): BigDecimal? =
        choose(values.map { it.stripTrailingZeros() }, label, warnings)

    private fun <T> choose(values: List<T>, label: String, warnings: MutableList<String>): T? {
        val candidates = values.distinct()
        if (candidates.size > 1) warnings += "Кілька різних значень для поля «$label» — потрібна ручна перевірка."
        return candidates.singleOrNull()
    }
}
