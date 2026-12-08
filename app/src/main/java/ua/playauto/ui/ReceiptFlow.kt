package ua.playauto

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

internal const val RECEIPT_PICK = 1002

/** A private, resumable UI draft; never a recorded purchase. */
internal data class ReceiptSession(
    val token: String = UUID.randomUUID().toString(),
    val entryId: Long = 0,
    val expected: String? = null,
    val zone: String,
    val attachmentId: String? = null,
    val remove: Boolean = false,
    val recognize: Boolean = false,
    val selecting: Boolean = false,
    val fields: Map<String, String> = emptyMap(),
    val warnings: String = "",
    val rawText: String = ""
) {
    fun encode(): String = JSONObject().apply {
        put("token", token); put("entry", entryId); expected?.let { put("expected", it) }
        put("zone", zone); attachmentId?.let { put("attachment", it) }
        put("remove", remove); put("recognize", recognize); put("selecting", selecting)
        put("fields", JSONObject(fields)); put("warnings", warnings); put("raw", rawText)
    }.toString()

    companion object {
        fun decode(value: String): ReceiptSession {
            val json = JSONObject(value)
            val fields = json.getJSONObject("fields")
            return ReceiptSession(json.getString("token"), json.getLong("entry"),
                json.optString("expected").ifEmpty { null }, json.getString("zone"),
                json.optString("attachment").ifEmpty { null }, json.getBoolean("remove"),
                json.getBoolean("recognize"), json.optBoolean("selecting"),
                fields.keys().asSequence().associateWith { fields.getString(it) },
                json.optString("warnings"), json.optString("raw"))
        }
    }
}

internal class ReceiptFlow(private val activity: MainActivity) {
    private val app get() = activity.app
    private val prefs = activity.getSharedPreferences("receipt_draft", Activity.MODE_PRIVATE)
    private var scope = newScope()
    private var busy = false
    private var pickerOpen = false
    private var visible = false
    private var progress: AlertDialog? = null
    private var previewDialog: AlertDialog? = null
    private var handledIntent: Intent? = null
    private var profileRevision = prefs.getLong("profileRevision", 0)
    private var state: ReceiptSession? = prefs.getString("draft", null)?.let {
        runCatching { ReceiptSession.decode(it) }.getOrNull()
    }
    internal val active get() = state != null || busy || pickerOpen

    fun close() {
        progress?.dismiss()
        previewDialog?.dismiss()
        scope.cancel()
    }

    fun synchronizeProfile(revision: Long) {
        if (revision <= profileRevision) return
        close()
        scope = newScope()
        profileRevision = revision
        state = null
        busy = false
        pickerOpen = false
        prefs.edit().putLong("profileRevision", revision).remove("draft").remove("discard_ids").apply()
    }

    private fun newScope() =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + ExpectedProfileEpoch(app.profileEpoch.value))

    fun visible(value: Boolean) {
        visible = value
        if (!visible) {
            hideProgress()
            previewDialog?.dismiss()
            previewDialog = null
        }
    }

    fun markHandled(intent: Intent) { handledIntent = intent }
    fun handled(intent: Intent) = handledIntent === intent

    fun current(session: ReceiptSession): ReceiptSession =
        state?.takeIf { it.token == session.token } ?: session

    fun update(session: ReceiptSession) {
        if (state?.token == session.token) persist(session)
    }

    private fun persist(session: ReceiptSession?) {
        state = session
        prefs.edit().putLong("profileRevision", profileRevision).apply {
            if (session == null) remove("draft") else putString("draft", session.encode())
        }.apply()
    }

    /** Record explicit discards before deleting, so rotation or process death cannot revive one. */
    private fun discardLater(id: String) {
        val discarded = prefs.getStringSet("discard_ids", emptySet()).orEmpty() + id
        prefs.edit().putStringSet("discard_ids", discarded).apply()
    }

    private suspend fun flushDiscards() {
        for (id in prefs.getStringSet("discard_ids", emptySet()).orEmpty().toList()) {
            app.attachments.cancel(id)
            val remaining = prefs.getStringSet("discard_ids", emptySet()).orEmpty() - id
            prefs.edit().putStringSet("discard_ids", remaining).apply()
        }
    }

    fun pickNew() {
        if (activity.maintenance.active) { notice("Спочатку завершіть або скасуйте чернетку ТО."); return }
        if (busy) return
        if (state != null) { resume(); return }
        scope.launch {
            val zone = app.mileage.vehicle().first().zoneId
            pick(ReceiptSession(zone = zone, recognize = true))
        }
    }

    @Suppress("DEPRECATION")
    fun pick(session: ReceiptSession) {
        if (activity.maintenance.active) { notice("Спочатку завершіть або скасуйте чернетку ТО."); return }
        if (busy || pickerOpen) return
        if (state != null && state?.token != session.token) {
            notice("Спочатку завершіть або скасуйте попередню чернетку.")
            return
        }
        persist(session.copy(selecting = true))
        pickerOpen = true
        try {
            activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), RECEIPT_PICK)
        } catch (_: Exception) {
            pickerOpen = false
            persist(session.copy(recognize = false, selecting = false))
            notice("Системний вибір зображень недоступний.")
            reopen()
        }
    }

    fun picked(uri: Uri?) {
        pickerOpen = false
        val session = state ?: return
        if (uri == null) {
            if (session.entryId == 0L && session.attachmentId == null && session.fields.isEmpty()) persist(null)
            else persist(session.copy(recognize = false, selecting = false))
            resume()
        } else import(uri, session)
    }

    @Suppress("DEPRECATION")
    fun receive(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || handled(intent)) return
        // Consume only once across a normal rotation/re-entry.
        markHandled(intent)
        if (busy || state != null || activity.mileageDialog != null) {
            notice("Спочатку завершіть або скасуйте попередню форму.")
            return
        }
        val uri = runCatching {
            require(intent.type?.startsWith("image/") == true)
            require((intent.clipData?.itemCount ?: 0) <= 1)
            val extra = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            val clip = intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            require(extra == null || clip == null || extra == clip)
            requireNotNull(extra ?: clip).also { require(it.scheme == "content") }
        }.getOrNull() ?: run {
            notice("Надішліть одне доступне зображення чека.")
            return
        }
        busy = true
        scope.launch {
            try {
                val session = ReceiptSession(zone = app.mileage.vehicle().first().zoneId, recognize = true, selecting = true)
                persist(session)
                busy = false
                import(uri, session)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { busy = false; notice("Не вдалося відкрити чернетку.") }
        }
    }

    private fun import(uri: Uri, session: ReceiptSession) {
        if (busy) return
        busy = true
        activity.mileageDialog?.dismiss()
        showProgress("Копіюємо чек…")
        scope.launch {
            try {
                val image = app.attachments.stage(uri)
                val old = session.attachmentId
                if (old != null && old != image.id) discardLater(old)
                persist(session.copy(attachmentId = image.id, remove = false, selecting = false))
                flushDiscards()
                if (session.recognize) recognize(image)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                state?.let { persist(it.copy(recognize = false, selecting = false)) }
                notice("Не вдалося прочитати зображення. Підтримуються доступні JPEG, PNG і WebP до 20 МіБ, 24 Мп.")
            } finally {
                busy = false
                hideProgress()
            }
            reopen()
        }
    }

    private suspend fun recognize(image: AttachmentDraft) {
        showProgress("Розпізнаємо чек офлайн…")
        val session = state ?: return
        try {
            val raw = LocalReceiptOcr(app).recognize(image.file)
            val parsed = withContext(Dispatchers.Default) { ReceiptParser.parse(raw) }
            val values = session.fields.toMutableMap()
            val candidates = mapOf("date" to parsed.date, "time" to parsed.time, "station" to parsed.station,
                "type" to parsed.fuelType, "volume" to parsed.liters, "currency" to parsed.currency,
                "nominal" to parsed.nominalPrice, "paid" to parsed.paid, "discount" to parsed.discount)
            candidates.forEach { (key, value) -> values[key] = value.orEmpty() }
            val warnings = parsed.warnings.joinToString("\n")
            persist(session.copy(recognize = false, fields = values, rawText = raw.take(24_000), warnings = warnings))
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            persist(session.copy(recognize = false,
                warnings = "Не вдалося розпізнати чек. Введіть потрібні поля вручну."))
        }
    }

    fun resume() {
        if (busy || pickerOpen || activity.mileageDialog != null) return
        busy = true
        scope.launch {
            try {
                flushDiscards()
                val pending = app.attachments.pending().filter { it.mimeType.startsWith("image/") }
                val session = state
                if (session == null) {
                    // An interruption between staging and saving UI metadata must not lose the file.
                    pending.firstOrNull()?.let {
                        persist(ReceiptSession(zone = app.mileage.vehicle().first().zoneId,
                            attachmentId = it.id, recognize = true))
                    }
                } else if (session.selecting) {
                    // A process may die after Room staged the new file but before the UI recorded its ID.
                    val replacement = pending.firstOrNull { it.id != session.attachmentId }
                    if (replacement != null) {
                        session.attachmentId?.let(::discardLater)
                        persist(session.copy(attachmentId = replacement.id, remove = false, selecting = false))
                        flushDiscards()
                    } else if (session.attachmentId == null && session.fields.isEmpty() && session.entryId == 0L) {
                        persist(null)
                    } else {
                        persist(session.copy(recognize = false, selecting = false))
                    }
                } else if (session.attachmentId == null && pending.size == 1) {
                    persist(session.copy(attachmentId = pending.single().id))
                } else if (session.attachmentId != null &&
                    pending.none { it.id == session.attachmentId }) {
                    // A commit may have completed immediately before a process interruption.
                    persist(null)
                    notice("Попередня чернетка більше не очікує збереження.")
                }
                val next = state
                if (next?.recognize == true) {
                    val image = next.attachmentId?.let { app.attachments.resume(it) }
                    if (image != null) recognize(image) else persist(next.copy(recognize = false))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice("Не вдалося відновити чернетку.") }
            finally { busy = false; hideProgress() }
            reopen()
        }
    }

    private fun reopen() {
        val session = state ?: return
        if (!visible || activity.isFinishing || activity.isDestroyed || activity.mileageDialog != null) return
        scope.launch {
            val entry = if (session.entryId == 0L) null else app.fuel.entries().first().find { it.id == session.entryId }
            if (session.entryId != 0L && (entry == null || entry.toString() != session.expected)) {
                notice("Запис змінився. Відкрийте його знову; попередню чернетку скасовано.")
                cancel(session)
                return@launch
            }
            if (!visible || activity.isFinishing || activity.isDestroyed || activity.mileageDialog != null) return@launch
            activity.focusStatistics()
            activity.editFuel(reportingZone(session.zone), entry, session)
        }
    }

    fun cancel(session: ReceiptSession) {
        if (state?.token != session.token) return
        val current = current(session)
        current.attachmentId?.let(::discardLater)
        persist(null)
        scope.launch {
            try { flushDiscards() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice("Не вдалося видалити тимчасовий чек.") }
        }
    }

    fun committed(session: ReceiptSession) {
        if (state?.token == session.token) persist(null)
    }

    fun remove(session: ReceiptSession): ReceiptSession {
        session.attachmentId?.let(::discardLater)
        val next = session.copy(attachmentId = null, remove = true, recognize = false)
        if (state?.token == session.token) persist(next)
        scope.launch {
            try { flushDiscards() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice("Не вдалося видалити тимчасовий чек.") }
        }
        return next
    }

    fun preview(entryId: Long?, draftId: String?) {
        scope.launch {
            try {
                val image = if (draftId != null) app.attachments.resume(draftId)
                    else entryId?.let { app.attachments.forFuel(it) }
                if (image == null) { notice("Чек не знайдено."); return@launch }
                val bitmap = withContext(Dispatchers.IO) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(image.file)) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val scale = minOf(1.0, 2560.0 / maxOf(info.size.width, info.size.height))
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1))
                    }
                }
                if (!visible || activity.isDestroyed || activity.isFinishing) { bitmap.recycle(); return@launch }
                val view = ImageView(activity).apply {
                    setImageBitmap(bitmap)
                    adjustViewBounds = true
                    contentDescription = "Зображення чека"
                }
                val scroll = ScrollView(activity)
                val horizontal = HorizontalScrollView(activity).apply { isFillViewport = true }
                horizontal.addView(view, activity.resources.displayMetrics.widthPixels - activity.dp(64), -2)
                scroll.addView(horizontal)
                var zoomed = false
                view.setOnClickListener {
                    zoomed = !zoomed
                    val width = if (zoomed) maxOf(bitmap.width, activity.resources.displayMetrics.widthPixels * 2)
                        else horizontal.width
                    view.layoutParams = view.layoutParams.apply { this.width = width; height = -2 }
                }
                previewDialog?.dismiss()
                previewDialog = AlertDialog.Builder(activity).setTitle("Чек · торкніться для збільшення")
                    .setView(scroll).setPositiveButton("Закрити", null).show().apply {
                        setOnDismissListener { view.setImageDrawable(null); bitmap.recycle() }
                    }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice("Не вдалося відкрити чек.") }
        }
    }

    private fun showProgress(label: String) {
        hideProgress()
        if (visible && !activity.isFinishing && !activity.isDestroyed) progress = AlertDialog.Builder(activity)
            .setMessage(label).setCancelable(false).show()
    }
    private fun hideProgress() { progress?.dismiss(); progress = null }
    private fun notice(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
