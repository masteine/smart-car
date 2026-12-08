package ua.playauto

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.text.method.DigitsKeyListener
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val fuelDate = DateTimeFormatter.ofPattern("dd.MM.uuuu · HH:mm:ss XXX", ukrainian)
private val fuelTime = DateTimeFormatter.ofPattern("HH:mm:ss", ukrainian)
private const val odometerTimeWindowMs = 5 * 60_000L
private const val brsmLabel = "БРСМ-Нафта"
private val fuelStations = listOf("BVS", "Автотранс", "OKKO", "WOG", brsmLabel)
private val fuelTypes = listOf("А-92", "А-95", "А-95+", "А-98", "А-100", "ДП", "ДП+", "LPG")

private fun fuelStationLabel(station: String) = if (station == "BRSM") brsmLabel else station

internal fun liters(milliliters: BigDecimal) = "${decimal(milliliters.movePointLeft(3))} л"

internal fun money(value: BigDecimal, currency: String, fractionDigits: Int = Fuel.currencyScale(currency)): String =
    NumberFormat.getNumberInstance(ukrainian).apply {
        minimumFractionDigits = fractionDigits
        maximumFractionDigits = fractionDigits
        roundingMode = RoundingMode.HALF_UP
    }.format(value) + " $currency"

internal fun amount(minor: BigDecimal, currency: String) = money(Fuel.major(minor, currency), currency)

internal fun price(value: BigDecimal, currency: String) =
    money(value, currency, maxOf(2, Fuel.currencyScale(currency))) + "/л"

internal fun MainActivity.fuelSummaryRows(parent: LinearLayout, summary: FuelSummary) {
    summaryRow(parent, "Придбано пального", summary.totalMilliliters?.let(::liters) ?: "Немає даних")
    if (summary.currencies.isEmpty()) {
        summaryRow(parent, "Витрати на пальне", "Немає даних")
        summaryRow(parent, "Фактична ціна літра", "Немає даних")
    } else {
        for (total in summary.currencies) {
            summaryRow(parent, "Витрати · ${total.currency}", amount(total.paidMinor, total.currency))
            summaryRow(parent, "Фактична ціна · ${total.currency}", price(total.effectivePrice, total.currency))
            text(parent, "Середньозважена за ${liters(total.milliliters)} у цій валюті.", 13, mist)
        }
    }
}

internal fun MainActivity.fuelHistory(parent: LinearLayout, entries: List<FuelEntry>, zone: ZoneId, from: Int = 0) {
    if (entries.isEmpty()) {
        text(parent, "Заправок поки немає. Додайте першу, щоб обліковувати пальне та витрати.", 15, mist)
        return
    }
    val sorted = entries.sortedWith(compareByDescending<FuelEntry> { it.measuredAtUtc }.thenByDescending { it.id })
    val end = minOf(from + 30, sorted.size)
    for (index in from until end) {
        val entry = sorted[index]
        val content = column(parent)
        space(content, 12)
        text(content, fuelStationLabel(entry.station), 19, snow, true)
        text(content, Instant.ofEpochMilli(entry.measuredAtUtc).atZone(zone).format(fuelDate), 14, mist)
        text(content, "${entry.fuelType} · ${liters(BigDecimal.valueOf(entry.milliliters))} · ${if (entry.fullTank) "Повний бак" else "Не повний бак"}", 15, snow)
        summaryRow(content, "Сплачено", amount(BigDecimal.valueOf(entry.paidMinor), entry.currency))
        summaryRow(content, "Номінальна ціна", money(BigDecimal.valueOf(entry.nominalPriceMillis, 3), entry.currency, 3) + "/л")
        if (entry.discountMinor != 0L) summaryRow(content, "Знижка", amount(BigDecimal.valueOf(entry.discountMinor), entry.currency))
        entry.odometerMeters?.let {
            text(content, "Одометр: ${kilometers(BigDecimal.valueOf(it))} · " +
                if (entry.odometerReadingId == null) "Без зв’язку з журналом" else "Підтверджено в журналі", 14, mist)
        }
        if (entry.comment.isNotBlank()) text(content, entry.comment, 14, mist)
        val receiptActions = column(content)
        scope.launch {
            if (app.attachments.forFuel(entry.id) != null) {
                button(receiptActions, "Переглянути чек") { receipts.preview(entry.id, null) }
            }
        }
        val actions = row(content)
        button(column(actions, 1f), "Редагувати заправку") { editFuel(zone, entry) }
        actions.addView(View(this), dp(6), 1)
        button(column(actions, 1f), "Видалити заправку") { confirmDeleteFuel(entry, zone) }.setTextColor(amber)
        space(content, 12)
        divider(content)
    }
    if (end < sorted.size) {
        val more = column(parent)
        button(more, "Показати ще заправки") {
            parent.removeView(more)
            fuelHistory(parent, sorted, zone, end)
        }
    }
}

private fun MainActivity.fuelNumber(parent: LinearLayout, name: String, value: String): EditText =
    field(parent, name, value, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL).apply {
        keyListener = DigitsKeyListener.getInstance("0123456789,.")
    }

private fun MainActivity.fuelSelect(parent: LinearLayout, label: String, prompt: String,
                                    choices: List<String>, initial: String): Spinner {
    // Keep an existing record or receipt value available in its own form.
    val options = if (initial.isNotBlank() && initial !in choices) choices + initial else choices
    return selectField(parent, label, listOf(prompt) + options, options.indexOf(initial) + 1)
}

private fun Spinner.fuelSelection(): String = if (selectedItemPosition > 0) selectedItem as String else ""

private fun MainActivity.fuelCheck(parent: LinearLayout, name: String, checked: Boolean): CheckBox = CheckBox(this).apply {
    text = name
    contentDescription = name
    isChecked = checked
    setTextColor(snow)
    minimumHeight = dp(48)
    parent.addView(this, -1, -2)
}

private fun fixedText(value: Long?, scale: Int): String =
    value?.let { BigDecimal.valueOf(it, scale).stripTrailingZeros().toPlainString() } ?: ""

private fun eventTimestamp(date: String, time: String, utcOffset: String, zone: ZoneId, original: Long?): Long {
    val localDate = requireNotNull(parseDate(date)) { "Введіть дійсну дату РРРР-ММ-ДД." }
    val localTime = requireNotNull(runCatching { LocalTime.parse(time.trim(), DateTimeFormatter.ISO_LOCAL_TIME) }.getOrNull()) {
        "Введіть час 00:00–23:59:59."
    }
    val local = LocalDateTime.of(localDate, localTime)
    val offsets = zone.rules.getValidOffsets(local)
    require(offsets.isNotEmpty()) { "Цього місцевого часу не існує через зміну годинника." }
    val previous = original?.let { Instant.ofEpochMilli(it).atZone(zone) }
    val enteredOffset = utcOffset.trim()
    val chosen = when {
        enteredOffset.isNotEmpty() -> requireNotNull(runCatching { ZoneOffset.of(enteredOffset) }.getOrNull()?.takeIf { it in offsets }) {
            "Допустимі зсуви UTC: ${offsets.joinToString(" або ")}."
        }
        offsets.size == 1 -> offsets.single()
        previous != null && previous.toLocalDateTime().truncatedTo(ChronoUnit.SECONDS) == local && previous.offset in offsets -> previous.offset
        else -> throw IllegalArgumentException("Цей час повторюється. Виберіть зсув UTC: ${offsets.joinToString(" або ")}.")
    }
    if (previous != null && previous.toLocalDateTime().truncatedTo(ChronoUnit.SECONDS) == local && previous.offset == chosen) {
        return previous.toInstant().toEpochMilli()
    }
    return local.toInstant(chosen).toEpochMilli()
}

@SuppressLint("SetTextI18n") // The existing single-locale app uses Ukrainian copy.
internal fun MainActivity.editFuel(zone: ZoneId, entry: FuelEntry? = null, receipt: ReceiptSession? = null) {
    val initial = (entry?.measuredAtUtc?.let(Instant::ofEpochMilli) ?: Instant.now()).atZone(zone)
    val currencyScale = Fuel.currencyScale(entry?.currency ?: "UAH")
    val form = formContent()
    var session = receipt ?: ReceiptSession(entryId = entry?.id ?: 0, expected = entry?.toString(), zone = zone.id)
    fun value(key: String, fallback: String) = session.fields[key] ?: fallback
    val imported = receipt?.attachmentId != null && entry == null
    val topPreview = if (receipt?.attachmentId != null) {
        text(form, "Переглянути чек", 16, mint, true).apply {
            minimumHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { receipts.preview(entry?.id, receipts.current(session).attachmentId) }
        }
    } else null
    if (session.rawText.isNotBlank() || session.warnings.isNotBlank()) {
        text(form, "Розпізнані значення — лише підказка. Звірте кожне поле із зображенням.", 14, amber)
        if (session.warnings.isNotBlank()) text(form, session.warnings, 14, amber)
        if (session.rawText.isNotBlank()) text(form, "Текст OCR", 16, mint, true).apply {
            minimumHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                AlertDialog.Builder(this@editFuel).setTitle("Розпізнаний текст")
                    .setMessage(session.rawText).setPositiveButton("Закрити", null).show()
            }
        }
        space(form, 8)
    }
    val date = field(form, "Дата (РРРР-ММ-ДД)", value("date", if (imported) "" else initial.toLocalDate().toString()))
    val time = field(form, "Час (ГГ:ХХ[:СС])", value("time", if (imported) "" else initial.format(fuelTime)))
    val offset = field(form, "Зсув UTC (за потреби)", value("offset", ""))
    fun fuelTimestamp() = eventTimestamp(date.text.toString(), time.text.toString(), offset.text.toString(), zone, entry?.measuredAtUtc)
    fun nearOdometerTime(readAt: Long): Boolean = try {
        fuelTimestamp() in (readAt - odometerTimeWindowMs)..(readAt + odometerTimeWindowMs)
    } catch (_: IllegalArgumentException) {
        false
    }
    text(form, "Зона: $zone. Зсув потрібен, лише якщо місцевий час повторюється.", 13, mist)
    val initialStation = value("station", entry?.station.orEmpty()).trim()
    val station = fuelSelect(form, "АЗС", "Виберіть АЗС", fuelStations, fuelStationLabel(initialStation))
    val type = fuelSelect(form, "Тип пального", "Виберіть тип пального", fuelTypes, value("type", entry?.fuelType.orEmpty()).trim())
    fun selectedStation(): String = when (val label = station.fuelSelection()) {
        brsmLabel -> if (initialStation == brsmLabel) initialStation else "BRSM"
        else -> label
    }
    val volume = fuelNumber(form, "Літри", value("volume", fixedText(entry?.milliliters, 3)))
    val currency = field(form, "Валюта (ISO 4217)", value("currency", if (imported) "" else entry?.currency ?: "UAH"))
    val nominal = fuelNumber(form, "Ціна за літр", value("nominal", fixedText(entry?.nominalPriceMillis, 3)))
    val paid = fuelNumber(form, "Сплачено", value("paid", fixedText(entry?.paidMinor, currencyScale)))
    val discount = fuelNumber(form, "Знижка", value("discount", if (imported) "" else fixedText(entry?.discountMinor ?: 0, currencyScale)))
    text(form, "Ціна за літр – до 3 десяткових знаків. Сплачено – сума після знижок і бонусів, знижка не віднімається повторно.", 13, mist)
    val odometer = fuelNumber(form, "Одометр, км", value("odometer", fixedText(entry?.odometerMeters, 3)))
    var obdOdometerAt = session.fields["obdOdometerAt"]?.toLongOrNull()
    if (obdOdometerAt?.let { !nearOdometerTime(it) } == true) {
        obdOdometerAt = null
        odometer.setText("")
    }
    val odometerSource = text(form, "З OBD2", 14, mint).apply {
        visibility = if (obdOdometerAt != null) View.VISIBLE else View.GONE
    }
    var odometerEdited = false
    val confirm = fuelCheck(form, "Підтвердити показник одометра", value("confirm", (entry?.odometerReadingId != null).toString()).toBoolean())
    text(form, "Якщо підтвердити — створимо або використаємо один факт у журналі за тією самою датою й часом. " +
        "Підтверджений показник залишиться навіть після видалення заправки; виправити його можна в журналі.", 13, mist)
    if (entry?.odometerReadingId != null) {
        text(form, "Наявний зв’язок збережеться, якщо не змінювати час і пробіг. Новий час або показник потребує окремого підтвердження.", 13, mist)
    }
    val full = fuelCheck(form, "Повний бак", value("full", (entry?.fullTank == true).toString()).toBoolean())
    val comment = field(form, "Коментар", value("comment", entry?.comment ?: "")).apply {
        setSingleLine(false)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        minLines = 2
    }
    val inputs = mapOf("date" to date, "time" to time, "offset" to offset,
        "volume" to volume, "currency" to currency, "nominal" to nominal, "paid" to paid,
        "discount" to discount, "odometer" to odometer, "comment" to comment)
    fun capture(): ReceiptSession = receipts.current(session).copy(
        fields = inputs.mapValues { it.value.text.toString() } +
            mapOf("station" to selectedStation(), "type" to type.fuelSelection(),
                "confirm" to confirm.isChecked.toString(), "full" to full.isChecked.toString()) +
            obdOdometerAt?.let { mapOf("obdOdometerAt" to it.toString()) }.orEmpty())
    text(form, "Чек", 19, snow, true)
    val attachmentActions = column(form)
    var existingAttachment = false
    fun renderAttachment() {
        attachmentActions.removeAllViews()
        val active = receipts.current(session)
        val hasImage = active.attachmentId != null || (existingAttachment && !active.remove)
        topPreview?.visibility = if (hasImage) View.VISIBLE else View.GONE
        if (hasImage) {
            text(attachmentActions, "Прикріплено зображення чека.", 14, mint)
            if (topPreview == null) button(attachmentActions, "Переглянути чек") { receipts.preview(entry?.id, active.attachmentId) }
            button(attachmentActions, "Прибрати чек") {
                session = receipts.remove(capture())
                renderAttachment()
            }
        }
        button(attachmentActions, if (hasImage) "Замінити чек вручну" else "Прикріпити чек вручну") {
            receipts.pick(capture().copy(recognize = false))
        }
        if (entry == null) button(attachmentActions, "Розпізнати інше зображення") {
            receipts.pick(capture().copy(recognize = true))
        }
    }
    renderAttachment()
    if (entry != null) scope.launch {
        existingAttachment = app.attachments.forFuel(entry.id) != null
        renderAttachment()
    }
    val message = text(form, "", 14, amber)
    val duplicate = fuelCheck(form, "Підтверджую, що це окремий чек", false).apply { visibility = View.GONE }
    fun fieldChanged() {
        if (obdOdometerAt?.let { !nearOdometerTime(it) } == true) {
            obdOdometerAt = null
            odometer.setText("")
            return
        }
        odometerSource.visibility = if (obdOdometerAt != null) View.VISIBLE else View.GONE
        session = capture()
        receipts.update(session)
        duplicate.isChecked = false
        duplicate.visibility = View.GONE
    }
    inputs.values.forEach { input -> input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (input === odometer) {
                odometerEdited = true
                obdOdometerAt = null
            }
            fieldChanged()
        }
        override fun afterTextChanged(s: Editable?) = Unit
    }) }
    station.onChoice(::fieldChanged)
    type.onChoice(::fieldChanged)
    confirm.setOnCheckedChangeListener { _, _ -> fieldChanged() }
    full.setOnCheckedChangeListener { _, _ -> fieldChanged() }
    val scroll = formScroll(form)
    fun revealError(text: String) {
        message.text = text
        scroll.post { scroll.smoothScrollTo(0, message.top) }
    }
    val dialog = trackMileageDialog(AlertDialog.Builder(this)
        .setTitle(if (entry == null) "Додати заправку" else "Редагувати заправку")
        .setView(scroll).setNegativeButton("Скасувати") { _, _ -> receipts.cancel(session) }
        .setOnCancelListener { receipts.cancel(session) }
        .setPositiveButton("Зберегти", null).show())
    form.requestFocus()
    val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    if (entry == null && "odometer" !in session.fields && nearOdometerTime(System.currentTimeMillis())) {
        scope.launch {
            val meters = app.readFuelOdometer() ?: return@launch
            val readAt = System.currentTimeMillis()
            if (dialog.isShowing && save.isEnabled && !odometerEdited && nearOdometerTime(readAt)) {
                odometer.setText(fixedText(meters, 3))
                obdOdometerAt = readAt
                fieldChanged()
            }
        }
    }
    save.setOnClickListener {
        message.text = ""
        val draft = try {
            val measuredAt = fuelTimestamp()
            require(measuredAt <= System.currentTimeMillis()) { "Заправка не може бути з майбутнього." }
            val code = currency.text.toString().trim().uppercase(Locale.ROOT)
            val scale = Fuel.currencyScale(code)
            fun number(input: EditText, digits: Int, positive: Boolean = false): Long {
                val value = try { Fuel.parseFixed(input.text.toString(), digits) } catch (_: IllegalArgumentException) {
                    input.error = "Вкажіть число з точністю до $digits десяткових знаків."
                    throw IllegalArgumentException("Перевірте поле «${input.hint}».")
                } catch (_: ArithmeticException) {
                    input.error = "Число завелике або має надто багато десяткових знаків."
                    throw IllegalArgumentException("Перевірте поле «${input.hint}».")
                }
                require(if (positive) value > 0 else value >= 0) { "Перевірте поле «${input.hint}»." }
                return value
            }
            val odometerMeters = if (odometer.text.isBlank()) null else number(odometer, 3)
            require(!confirm.isChecked || odometerMeters != null) { "Вкажіть одометр для підтвердження показника." }
            val stationValue = selectedStation()
            val typeValue = type.fuelSelection()
            require(stationValue.isNotBlank()) { "Виберіть АЗС." }
            require(typeValue.isNotBlank()) { "Виберіть тип пального." }
            FuelEntry(id = entry?.id ?: 0, measuredAtUtc = measuredAt, station = stationValue,
                fuelType = typeValue, milliliters = number(volume, 3, positive = true),
                nominalPriceMillis = number(nominal, 3), paidMinor = number(paid, scale),
                discountMinor = if (discount.text.isBlank()) 0 else number(discount, scale), currency = code,
                odometerMeters = odometerMeters, odometerReadingId = entry?.odometerReadingId,
                fullTank = full.isChecked, comment = comment.text.toString().trim())
        } catch (e: IllegalArgumentException) {
            revealError(e.message ?: "Перевірте поля заправки.")
            return@setOnClickListener
        } catch (_: ArithmeticException) {
            revealError("Значення завелике або має надто багато десяткових знаків.")
            return@setOnClickListener
        }
        dialog.busy(true)
        val latest = capture()
        val attachment = when {
            latest.attachmentId != null -> FuelAttachmentChange.Replace(latest.attachmentId)
            latest.remove -> FuelAttachmentChange.Remove
            else -> FuelAttachmentChange.Keep
        }
        scope.launch {
            try {
                app.fuel.save(draft, confirm.isChecked, expected = entry, attachment = attachment,
                    allowDuplicate = duplicate.isChecked)
                receipts.committed(latest)
                dialog.dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (_: FuelDuplicateException) {
                duplicate.visibility = View.VISIBLE
                revealError("Можливий дублікат: те саме зображення або схожі дата, АЗС, літри й оплата. Перевірте історію. Для окремої заправки підтвердьте нижче.")
                dialog.busy(false)
            } catch (e: IllegalArgumentException) {
                revealError(e.message ?: "Перевірте значення заправки.")
                dialog.busy(false)
            } catch (_: Exception) {
                revealError("Не вдалося зберегти заправку. Перевірте вільне місце й повторіть спробу.")
                dialog.busy(false)
            }
        }
    }
}

private fun MainActivity.confirmDeleteFuel(entry: FuelEntry, zone: ZoneId) {
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Видалити заправку?")
        .setMessage("${fuelStationLabel(entry.station)} · ${Instant.ofEpochMilli(entry.measuredAtUtc).atZone(zone).format(fuelDate)}\n" +
            "${liters(BigDecimal.valueOf(entry.milliliters))} · ${amount(BigDecimal.valueOf(entry.paidMinor), entry.currency)}\n" +
            "Підтверджений показник одометра в журналі залишиться.")
        .setNegativeButton("Скасувати", null).setPositiveButton("Видалити", null).show())
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        dialog.busy(true)
        scope.launch {
            try {
                app.fuel.delete(entry.id)
                dialog.dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                dialog.setMessage("Не вдалося видалити заправку. Повторіть спробу.")
                dialog.busy(false)
            }
        }
    }
}
