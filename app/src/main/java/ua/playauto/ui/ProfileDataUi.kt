package ua.playauto

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.os.Bundle
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal fun MainActivity.profileDataSection() {
    section("Експорт і резервні копії")
    text(page, "Експорт містить записи для перегляду. Резервна копія містить також вкладення й підходить для відновлення профілю.", 14, mist)
    button(page, "Експортувати CSV (ZIP)") { profileFiles.pick(ProfileDocument.CSV) }
    button(page, "Експортувати JSON") { profileFiles.pick(ProfileDocument.JSON) }
    button(page, "Створити резервну копію") { profileFiles.pick(ProfileDocument.BACKUP) }
    button(page, "Відновити з резервної копії") { profileFiles.pick(ProfileDocument.RESTORE) }
}

internal enum class ProfileDocument(
    val request: Int,
    private val mime: String,
    private val filename: String? = null
) {
    CSV(1005, "application/zip", "CSV.zip"),
    JSON(1006, "application/json", "export.json"),
    BACKUP(1007, "application/zip", "backup.zip"),
    RESTORE(1008, "*/*"),
    PREVIOUS(1009, "application/zip", "before-restore.zip");

    fun intent(): Intent = Intent(
        if (filename == null) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT
    ).setType(mime).addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true).apply {
        if (filename == null) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        else {
            val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())
                .format(Instant.now())
            putExtra(Intent.EXTRA_TITLE, "PlayAuto-$stamp-$filename")
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }
}

/** Keeps the validated preview and an in-flight operation across a configuration change. */
internal class ProfileDataUi(private val app: PlayApp, savedState: Bundle?) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activity: MainActivity? = null
    private var visible = false
    private var dialog: AlertDialog? = null
    private var picker: ProfileDocument? = ProfileDocument.entries.find {
        it.request == savedState?.getInt(PICKER_STATE)
    }
    private var preview: RestorePreview? = null
    private var progress: String? = null
    private var waitsForTrip = false
    private var work: Job? = null
    private var failure: String? = null
    private var success: String? = null
    val active get() = picker != null || progress != null || preview != null || failure != null || success != null

    fun attach(host: MainActivity) { activity = host }

    fun detach(retain: Boolean) {
        visible(false)
        activity = null
        if (!retain) {
            scope.cancel()
            preview?.close()
            preview = null
        }
    }

    fun save(out: Bundle) { picker?.let { out.putInt(PICKER_STATE, it.request) } }

    fun visible(value: Boolean) {
        visible = value
        render()
    }

    @Suppress("DEPRECATION")
    fun pick(document: ProfileDocument) {
        val host = activity ?: return
        if (progress != null || picker != null) return
        if (document == ProfileDocument.PREVIOUS && preview?.replacesExisting != true) return
        picker = document
        render()
        try {
            host.startActivityForResult(document.intent(), document.request)
        } catch (_: ActivityNotFoundException) {
            picker = null
            failure = "На телефоні немає системного засобу вибору файлів."
            render()
        } catch (_: SecurityException) {
            picker = null
            failure = ACCESS_DENIED
            render()
        }
    }

    fun picked(request: Int, result: Int, data: Intent?) {
        val document = ProfileDocument.entries.find { it.request == request } ?: return
        if (picker != null && picker != document) return
        picker = null
        if (result != Activity.RESULT_OK) {
            render()
            if (!active) activity?.resumeForms()
            return
        }
        val uri = data?.data
        if (uri?.scheme != "content") {
            failure = ACCESS_DENIED
            render()
            return
        }
        when (document) {
            ProfileDocument.CSV, ProfileDocument.JSON -> perform("Експортуємо записи…") {
                app.profileData.export(uri, document == ProfileDocument.CSV)
                success = "Експорт збережено."
            }
            ProfileDocument.BACKUP -> perform("Створюємо копію. Якщо поїздка триває, дочекаємося її завершення…",
                waitForTrip = true) {
                app.profileData.backup(uri)
                success = "Резервну копію збережено."
            }
            ProfileDocument.RESTORE -> perform("Перевіряємо записи та вкладення в резервній копії…") {
                preview?.close()
                preview = null
                preview = app.profileData.inspect(uri)
            }
            ProfileDocument.PREVIOUS -> {
                val validated = preview
                if (validated == null) {
                    failure = "Перегляд копії завершився. Виберіть архів знову й підтвердьте заміну."
                    render()
                } else restore(validated, uri)
            }
        }
    }

    private fun restore(validated: RestorePreview, previous: Uri?) {
        preview = null
        perform("Відновлюємо профіль. Якщо поїздка триває, дочекаємося її завершення…",
            waitForTrip = true, onFinished = validated::close) {
            app.profileData.restore(validated, previous)
            success = if (previous == null) "Профіль відновлено."
            else "Копію попереднього профілю збережено. Профіль відновлено."
        }
    }

    private fun perform(
        message: String,
        waitForTrip: Boolean = false,
        onFinished: (() -> Unit)? = null,
        operation: suspend () -> Unit
    ) {
        check(work == null)
        progress = message
        waitsForTrip = waitForTrip
        render()
        val job = scope.launch {
            try {
                operation()
            } catch (_: CancellationException) {
                // A storage transaction may have committed just before this coroutine was canceled.
                success = "Операцію перервано. Перед повторною спробою перевірте результат."
            } catch (error: Exception) {
                failure = when (error) {
                    is InvalidProfileArchive -> error.message ?: "Архів пошкоджений або має непідтримуваний формат."
                    is ProfileChangedException, is ProfileReplacementRequired ->
                        "Профіль змінився. Виберіть архів знову й перевірте оновлені дані."
                    else -> when {
                        error.hasCause<SQLiteFullException>() ||
                            error.hasCause<ErrnoException> { it.errno == OsConstants.ENOSPC } ->
                            "Недостатньо місця. Звільніть місце або виберіть інше сховище."
                        error.hasCause<SecurityException>() || error.hasCause<FileNotFoundException>() -> ACCESS_DENIED
                        else -> "Не вдалося завершити операцію. Перевірте доступ до файлу й вільне місце."
                    }
                }
            } finally {
                progress = null
                waitsForTrip = false
                work = null
                render()
            }
        }
        work = job
        onFinished?.let { cleanup -> job.invokeOnCompletion { cleanup() } }
    }

    private fun render() {
        dialog?.dismiss()
        dialog = null
        val host = activity ?: return
        if (!visible || host.isFinishing || host.isDestroyed) return
        val error = failure
        val confirmation = success
        val busy = progress
        val staged = preview
        dialog = when {
            error != null -> AlertDialog.Builder(host).setTitle("Операція не завершена")
                .setMessage(error).setCancelable(false).setPositiveButton("Гаразд") { _, _ ->
                    failure = null
                    render()
                    if (!active) host.resumeForms()
                }.show()
            confirmation != null -> AlertDialog.Builder(host).setMessage(confirmation)
                .setCancelable(false).setPositiveButton("Гаразд") { _, _ ->
                    success = null
                    render()
                    if (!active) host.resumeForms()
                }.show()
            picker != null -> null
            busy != null -> AlertDialog.Builder(host).setMessage(busy).setCancelable(false)
                .setNegativeButton("Скасувати", null).apply {
                    if (waitsForTrip && app.live.value.phase != Phase.IDLE) setNeutralButton("Зупинити запис", null)
                }.show().apply {
                    getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { button ->
                        button.isEnabled = false
                        work?.cancel()
                    }
                    getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { button ->
                        button.isEnabled = false
                        app.start("stop")
                    }
                }
            staged != null -> summary(host, staged)
            else -> null
        }
    }

    private fun summary(host: MainActivity, staged: RestorePreview): AlertDialog {
        val zone = reportingZone(staged.reportingZone)
        val created = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
            .withLocale(ukrainian).withZone(zone).format(Instant.ofEpochMilli(staged.createdAtUtc))
        val description = buildString {
            appendLine("Створено $created")
            appendLine("Часова зона звітів · ${staged.reportingZone}")
            appendLine()
            staged.counts.forEach { (table, count) -> appendLine("${tableLabel(table)} · $count") }
            appendLine()
            append(if (staged.replacesExisting)
                "Дані поточного профілю буде повністю замінено. Виберіть, куди зберегти копію поточного профілю перед заміною."
                else "Дані буде відновлено в порожній профіль.")
        }
        return AlertDialog.Builder(host).setTitle("Перегляд резервної копії").setMessage(description)
            .setNegativeButton("Скасувати") { _, _ -> discard() }.setOnCancelListener { discard() }
            .setPositiveButton(if (staged.replacesExisting) "Зберегти копію й замінити" else "Відновити") { _, _ ->
                if (staged.replacesExisting) pick(ProfileDocument.PREVIOUS) else restore(staged, null)
            }.show()
    }

    private fun discard() {
        preview?.close()
        preview = null
        render()
        activity?.resumeForms()
    }

    private fun tableLabel(table: String) = when (table) {
        "Vehicle" -> "Автомобілі"
        "Trip" -> "Поїздки"
        "Sample" -> "Виміри"
        "TripEvent" -> "Події поїздок"
        "OdometerReading" -> "Показники одометра"
        "FuelEntry" -> "Заправки"
        "Attachment" -> "Вкладення"
        "MaintenanceEntry" -> "Записи ТО"
        "MaintenancePart" -> "Запчастини"
        "ReminderPlan" -> "Нагадування"
        "MonthlyGoal" -> "Місячні цілі"
        else -> table
    }

    private companion object {
        const val PICKER_STATE = "profileDocumentRequest"
        const val ACCESS_DENIED = "Файл недоступний. Перевірте дозвіл або виберіть інший файл чи місце збереження."
    }
}

private inline fun <reified T : Throwable> Throwable.hasCause(matches: (T) -> Boolean = { true }) =
    generateSequence(this) { it.cause }.take(12).any { it is T && matches(it) }
