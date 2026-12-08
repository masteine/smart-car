package ua.playauto

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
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
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.util.UUID

internal const val MAINTENANCE_PICK = 1003

/** Private form state, independent from M3 receipt drafts. */
internal data class MaintenanceSession(
    val token: String = UUID.randomUUID().toString(),
    val entryId: Long = 0,
    val expected: String = "",
    val zone: String,
    val fields: Map<String, String> = emptyMap(),
    val parts: List<Map<String, String>> = emptyList(),
    val existingIds: List<String> = emptyList(),
    val pendingIds: List<String> = emptyList(),
    val selecting: Boolean = false
) {
    fun encode(): String = JSONObject().apply {
        put("token", token); put("entry", entryId); put("expected", expected); put("zone", zone)
        put("fields", JSONObject(fields)); put("parts", JSONArray(parts.map { JSONObject(it) }))
        put("existing", JSONArray(existingIds)); put("pending", JSONArray(pendingIds)); put("selecting", selecting)
    }.toString()

    companion object {
        fun decode(value: String): MaintenanceSession {
            val json = JSONObject(value)
            fun map(obj: JSONObject) = obj.keys().asSequence().associateWith(obj::getString)
            fun ids(name: String) = json.getJSONArray(name).let { array -> List(array.length(), array::getString) }
            return MaintenanceSession(json.getString("token"), json.getLong("entry"), json.getString("expected"),
                json.getString("zone"), map(json.getJSONObject("fields")),
                json.getJSONArray("parts").let { array -> List(array.length()) { map(array.getJSONObject(it)) } },
                ids("existing"), ids("pending"), json.getBoolean("selecting"))
        }
    }
}

internal class MaintenanceFlow(private val activity: MainActivity) {
    private val app get() = activity.app
    private val prefs = activity.getSharedPreferences("maintenance_draft", Activity.MODE_PRIVATE)
    private var scope = newScope()
    private var profileRevision = prefs.getLong("profileRevision", 0)
    private var state: MaintenanceSession? = prefs.getString("draft", null)?.let {
        runCatching { MaintenanceSession.decode(it) }.getOrNull()
    }
    private var visible = false
    private var busy = false
    private var pickerOpen = false
    private var importing = false
    private var progress: AlertDialog? = null
    internal var previewDialog: AlertDialog? = null
        private set
    val active get() = state != null || busy || pickerOpen

    fun visible(value: Boolean) {
        visible = value
        if (!value) { previewDialog?.dismiss(); hideProgress() }
        else if (importing) showProgress()
    }

    fun close() {
        previewDialog?.dismiss()
        hideProgress()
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
        importing = false
        prefs.edit().putLong("profileRevision", revision).remove("draft").remove("discard_ids").apply()
    }

    private fun newScope() =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + ExpectedProfileEpoch(app.profileEpoch.value))

    fun current(session: MaintenanceSession) = state?.takeIf { it.token == session.token } ?: session

    private fun persist(session: MaintenanceSession?) {
        state = session
        prefs.edit().putLong("profileRevision", profileRevision).apply {
            if (session == null) remove("draft") else putString("draft", session.encode())
        }.apply()
    }

    fun update(session: MaintenanceSession) {
        if (state?.token == session.token) persist(session)
    }

    fun open(zone: ZoneId, record: MaintenanceRecord? = null) {
        if (active) { resume(); return }
        if (activity.receipts.active) { notice("Спочатку завершіть або скасуйте чернетку чека."); return }
        if (activity.mileageDialog != null) return
        persist(MaintenanceSession(entryId = record?.entry?.id ?: 0, expected = record?.toString().orEmpty(),
            zone = zone.id, existingIds = record?.attachments?.map { it.id }.orEmpty()))
        activity.editMaintenance(zone, record, checkNotNull(state))
    }

    @Suppress("DEPRECATION")
    fun pick(session: MaintenanceSession) {
        if (busy || pickerOpen || state?.token != session.token) return
        persist(session.copy(selecting = true))
        pickerOpen = true
        try {
            activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/jpeg", "image/png", "image/webp", "application/pdf"))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), MAINTENANCE_PICK)
        } catch (_: Exception) {
            pickerOpen = false
            persist(session.copy(selecting = false))
            notice("Системний вибір файлів недоступний.")
        }
    }

    fun picked(uri: Uri?) {
        pickerOpen = false
        val session = state ?: return
        if (uri == null) {
            persist(session.copy(selecting = false))
            resume()
            return
        }
        if (busy) return
        busy = true
        importing = true
        activity.mileageDialog?.dismiss()
        showProgress()
        scope.launch {
            try {
                val document = app.attachments.stage(uri, allowDocuments = true)
                persist(session.copy(pendingIds = session.pendingIds + document.id, selecting = false))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                persist(session.copy(selecting = false))
                notice("Не вдалося прочитати файл. Підтримуються JPEG, PNG, WebP та PDF до 20 МіБ.")
            } finally { busy = false; importing = false; hideProgress() }
            reopen()
        }
    }

    private fun showProgress() {
        if (!visible || progress != null || activity.isFinishing || activity.isDestroyed) return
        progress = AlertDialog.Builder(activity).setMessage("Копіюємо й перевіряємо вкладення…")
            .setCancelable(false).show()
    }

    private fun hideProgress() { progress?.dismiss(); progress = null }

    private fun discardLater(ids: Collection<String>) {
        val discarded = prefs.getStringSet("discard_ids", emptySet()).orEmpty() + ids
        prefs.edit().putStringSet("discard_ids", discarded).apply()
    }

    private suspend fun flushDiscards() {
        for (id in prefs.getStringSet("discard_ids", emptySet()).orEmpty().toList()) {
            app.attachments.cancelMaintenance(id)
            prefs.edit().putStringSet("discard_ids", prefs.getStringSet("discard_ids", emptySet()).orEmpty() - id).apply()
        }
    }

    private fun flushAsync() = scope.launch {
        try { flushDiscards() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice("Не вдалося прибрати тимчасове вкладення.") }
    }

    fun remove(session: MaintenanceSession, id: String): MaintenanceSession {
        if (id in session.pendingIds) discardLater(listOf(id))
        val next = session.copy(existingIds = session.existingIds - id, pendingIds = session.pendingIds - id)
        update(next)
        flushAsync()
        return next
    }

    fun cancel(session: MaintenanceSession) {
        if (state?.token != session.token) return
        discardLater(current(session).pendingIds)
        persist(null)
        flushAsync()
    }

    fun committed(session: MaintenanceSession) {
        if (state?.token == session.token) persist(null)
    }

    fun resume() {
        if (busy || pickerOpen || activity.mileageDialog != null) return
        if (state == null && prefs.getStringSet("discard_ids", emptySet()).orEmpty().isEmpty()) return
        busy = true
        scope.launch {
            try {
                flushDiscards()
                val session = state
                if (session != null) {
                    val pending = app.attachments.pendingMaintenance().map { it.id }
                    if (session.selecting) {
                        // A process can die between staging the file and recording its ID.
                        persist(session.copy(pendingIds = (session.pendingIds + pending).distinct(), selecting = false))
                    } else if (session.pendingIds.any { it !in pending }) {
                        // If every new document has an owner, a save committed just before interruption.
                        // Otherwise preserve the draft for explicit review, but omit unavailable files.
                        val committed = session.pendingIds.none { it in pending } && app.maintenance.entries().first().any {
                            (session.entryId == 0L || session.entryId == it.entry.id) &&
                                it.attachments.map { row -> row.id }.containsAll(session.pendingIds)
                        }
                        if (committed) persist(null)
                        else {
                            persist(session.copy(pendingIds = session.pendingIds.filter { it in pending }))
                            notice("Деякі тимчасові вкладення недоступні. Перевірте форму перед збереженням.")
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice("Не вдалося відновити форму ТО.") }
            finally { busy = false }
            reopen()
        }
    }

    private fun reopen() {
        val session = state ?: return
        if (!visible || activity.isFinishing || activity.isDestroyed || activity.mileageDialog != null) return
        scope.launch {
            val record = if (session.entryId == 0L) null else app.maintenance.entries().first().find { it.entry.id == session.entryId }
            if (session.entryId != 0L && record?.toString() != session.expected) {
                cancel(session)
                notice("Запис ТО змінився. Відкрийте його знову.")
                return@launch
            }
            if (!visible || activity.isFinishing || activity.isDestroyed || activity.mileageDialog != null) return@launch
            activity.focusStatistics()
            activity.editMaintenance(reportingZone(session.zone), record, session)
        }
    }

    fun preview(id: String) = scope.launch {
        try {
            val file = app.attachments.preview(id) ?: run { notice("Вкладення недоступне."); return@launch }
            if (!visible || activity.isFinishing || activity.isDestroyed) return@launch
            if (file.mimeType == "application/pdf") previewPdf(file)
            else {
                val bitmap = withContext(Dispatchers.IO) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file.file)) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val scale = minOf(1.0, 1600.0 / maxOf(info.size.width, info.size.height))
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1))
                    }
                }
                if (!visible || activity.isFinishing || activity.isDestroyed) { bitmap.recycle(); return@launch }
                val image = ImageView(activity).apply {
                    contentDescription = "Зображення вкладення"
                    adjustViewBounds = true
                    setImageBitmap(bitmap)
                }
                previewDialog?.dismiss()
                val dialog = AlertDialog.Builder(activity).setTitle("Вкладення ТО")
                    .setView(ScrollView(activity).apply { addView(image, -1, -2) })
                    .setPositiveButton("Закрити", null).show()
                previewDialog = dialog
                dialog.setOnDismissListener { image.setImageDrawable(null); bitmap.recycle(); if (previewDialog == dialog) previewDialog = null }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice("Не вдалося відкрити вкладення.") }
    }

    @SuppressLint("SetTextI18n") // Ukrainian page labels in the existing single-locale application.
    private fun previewPdf(file: AttachmentDraft) {
        val form = activity.formContent()
        val image = ImageView(activity).apply { adjustViewBounds = true; contentDescription = "Сторінка PDF" }
        form.addView(image, -1, -2)
        val label = activity.text(form, "Завантаження…", 14, mist)
        var index = 0
        var count = 0
        var loading = false
        var bitmap: android.graphics.Bitmap? = null
        lateinit var render: () -> Unit
        val previous = activity.button(form, "Попередня сторінка") { if (!loading && index > 0) { index--; render() } }
        val next = activity.button(form, "Наступна сторінка") { if (!loading && index + 1 < count) { index++; render() } }
        previewDialog?.dismiss()
        val dialog = AlertDialog.Builder(activity).setTitle("Документ PDF")
            .setView(activity.formScroll(form)).setPositiveButton("Закрити", null).show()
        previewDialog = dialog
        dialog.setOnDismissListener {
            image.setImageDrawable(null); bitmap?.recycle(); bitmap = null
            if (previewDialog == dialog) previewDialog = null
        }
        render = {
            loading = true; previous.isEnabled = false; next.isEnabled = false
            scope.launch {
                try {
                    val page = MaintenancePdf.render(app, file.file, index)
                    if (!dialog.isShowing) { page.bitmap.recycle(); return@launch }
                    image.setImageDrawable(null); bitmap?.recycle()
                    bitmap = page.bitmap; image.setImageBitmap(page.bitmap)
                    count = page.pageCount
                    label.text = "Сторінка ${index + 1} / $count"
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { label.text = "Не вдалося показати сторінку PDF." }
                finally { loading = false; previous.isEnabled = index > 0; next.isEnabled = index + 1 < count }
            }
        }
        render()
    }

    private fun notice(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
