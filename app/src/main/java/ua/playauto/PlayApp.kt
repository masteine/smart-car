package ua.playauto

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.car.app.connection.CarConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ua.playauto.TripCoordinator.Effect
import ua.playauto.TripCoordinator.Input
import java.time.Instant

class PlayApp : Application() {
    private val prefs by lazy { getSharedPreferences("recorder", MODE_PRIVATE) }
    private val database by lazy { TripDatabase.builder(this).build() }
    val repo by lazy { TripRepository(database) }
    internal val mileage by lazy { MileageRepository(database) }
    internal val attachments by lazy { AttachmentStore(database, this) }
    internal val fuel by lazy { FuelRepository(database, attachments) }
    internal val maintenance by lazy { MaintenanceRepository(database, attachments) }
    internal val goals by lazy { MonthlyGoalRepository(database) }
    private val reminderNotifications by lazy { ReminderNotifications(this) }
    internal val reminders by lazy { ReminderRepository(database, cancelNotification = reminderNotifications::cancel) }
    internal val profileData by lazy {
        ProfileData(this, database, attachments, ::pauseProfileRecorder, afterRestore = {
            state.value = Live(projection = state.value.projection)
            reminderNotifications.cancelMaintenance()
        })
    }
    internal val profileEpoch get() = database.profileWrites.epoch
    internal suspend fun profileRevision(): Long = database.profileRevision().current() ?: 0L
    private val writer by lazy { TripWriter(repo) }
    private val coordinator by lazy { TripCoordinator(prefs.getBoolean("blocked", false)) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val trace by lazy { ConnectionTrace(noBackupFilesDir, scope) }
    private val serial = Mutex()
    @Volatile private var profilePaused = false
    private val state = MutableStateFlow(Live())
    val live = state.asStateFlow()
    private var screen = false
    private var pending = false
    private var broken = false
    private var owner: RecordingService? = null
    private var collector: Job? = null
    private var odometerRequests: Channel<CompletableDeferred<Long?>>? = null
    private var timer: Job? = null
    private var generation = 0L
    // Snapshot arrival times before waiting for previous database transactions.
    private var eventTime = 0L
    private var eventUtc = 0L

    private fun saved(key: String) = prefs.getString(key, "").orEmpty()
    val settings get() = Settings(
        saved("elm"), saved("elmName"),
        prefs.getStringSet("carDevices", null)?.toSet() ?: setOfNotNull(saved("car").takeIf { it.isNotBlank() }),
        prefs.getBoolean("auto", false), prefs.getBoolean("elmBle", false)
    )

    override fun onCreate() {
        super.onCreate()
        // Android appends the service class to an isolated process name on some releases.
        // Do not initialize prefs, Room or radio state in the data-less PDF worker.
        if (Application.getProcessName().startsWith("$packageName:maintenancePdf")) return
        ProfileData.cleanInterrupted(this)
        state.value = Live(message = saved("notice"))
        enqueue { repo.recover() }
        scope.launch {
            try { attachments.cleanup() } catch (e: CancellationException) { throw e } catch (_: Exception) {
                // Retry at the next launch. Never disturb existing purchases on cleanup failure.
            }
        }
        scope.launch {
            // Room invalidation is emitted only after committed changes. This includes actual
            // readings saved atomically with fuel, not unconfirmed input or speed estimates.
            combine(mileage.vehicle(), mileage.readings(), reminders.plans()) { _, _, plans ->
                plans.any { it.dueEpochDay != null }
            }.collect { hasCalendarPlans ->
                try {
                    ReminderScheduler.update(this@PlayApp, hasCalendarPlans)
                    evaluateReminders()
                } catch (e: CancellationException) { throw e } catch (_: Exception) {
                    // A failed optional background reminder must not interrupt trip recording.
                }
            }
        }
        if (!BuildConfig.DEMO) {
            scope.launch {
                while (isActive) {
                    pruneJournal()
                    trace.prune()
                    delay(86_400_000L)
                }
            }
            trace.record("PROCESS start version=${BuildConfig.VERSION_NAME} sdk=${Build.VERSION.SDK_INT} device=${Build.MANUFACTURER} ${Build.MODEL}")
            // One observer per process, independent of Activity visibility. No idle service.
            CarConnection(this).type.observeForever { type ->
                val allowStart = !profilePaused
                val projection = when (type) {
                    CarConnection.CONNECTION_TYPE_PROJECTION -> Projection.ON
                    CarConnection.CONNECTION_TYPE_NOT_CONNECTED, CarConnection.CONNECTION_TYPE_NATIVE -> Projection.OFF
                    else -> Projection.UNKNOWN
                }
                enqueue {
                    if (projection != coordinator.projection) {
                        log(when (projection) {
                            Projection.ON -> "projected"
                            Projection.OFF -> "off"
                            Projection.UNKNOWN -> "unknown"
                        })
                        step(Input.Project(projection))
                        if (projection == Projection.ON && allowStart) maybeAuto()
                    }
                }
            }
        }
    }

    /** Includes startup before the first sensor sample, as well as sessions with a Room row. */
    internal suspend fun pauseProfileRecorder(block: suspend () -> Boolean): Boolean = withContext(Dispatchers.Main.immediate) {
        serial.withLock {
            if (pending || owner != null) return@withLock false
            profilePaused = true
            try { block() } finally { profilePaused = false }
        }
    }

    private fun enqueue(work: suspend () -> Unit) {
        val time = SystemClock.elapsedRealtime()
        val utc = System.currentTimeMillis()
        scope.launch {
            serial.withLock {
                if (broken) return@withLock
                eventTime = time
                eventUtc = utc
                try {
                    work()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    broken = true
                    release()
                    notice("storage")
                    state.value = state.value.copy(phase = Phase.IDLE)
                }
            }
        }
    }

    fun journal() = recentJournal(saved("journal"), Instant.now(), display = true)

    @Synchronized
    internal fun pruneJournal() {
        val previous = saved("journal")
        val retained = recentJournal(previous, Instant.now())
        if (retained != previous) prefs.edit().putString("journal", retained).apply()
    }
    internal fun exportTrace(uri: android.net.Uri) {
        scope.launch {
            val result = try {
                val header = "PlayAuto ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n"
                val recent = journal()
                val detail = trace.snapshot()
                withContext(Dispatchers.IO) {
                    val stream = contentResolver.openOutputStream(uri, "wt")
                        ?: throw java.io.IOException("Cannot open document")
                    stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(header)
                        writer.write("Останні події (від нових до старих)\n$recent\n\nДетальний журнал (UTC, від старих до нових)\n")
                        writer.write(detail)
                    }
                }
                "Журнал збережено"
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                "Не вдалося зберегти журнал. Виберіть інше місце й повторіть спробу."
            }
            android.widget.Toast.makeText(this@PlayApp, result, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    @Synchronized
    private fun log(code: String, detail: String? = null) {
        if (!BuildConfig.DEMO) trace.record(listOfNotNull("EVENT $code", detail).joinToString(" "))
        val entry = listOfNotNull("${label(code)} [$code]", detail).joinToString(" · ")
        val retained = recentJournal(saved("journal"), Instant.now(), newEvent = entry)
        prefs.edit().putString("journal", retained).apply()
    }

    fun notice(code: String) {
        log(code)
        prefs.edit().putString("notice", label(code)).apply()
        state.value = state.value.copy(message = label(code))
    }

    fun configure(settings: Settings) {
        if (BuildConfig.DEMO || pending || owner != null) return
        val carDevices = settings.carDevices.filterNot { it.isBlank() || it.equals(settings.elm, ignoreCase = true) }.toSet()
        val wake = Build.VERSION.SDK_INT <= 30 && settings.auto && settings.elm.isNotBlank() &&
            carDevices.isNotEmpty()
        prefs.edit().putInt("version", 2)
            .putString("elm", settings.elm).putString("elmName", settings.elmName)
            .putBoolean("elmBle", settings.elmBle)
            .putStringSet("carDevices", carDevices).remove("car").remove("carName")
            .putBoolean("auto", settings.auto).putString("notice", "").apply()
        packageManager.setComponentEnabledSetting(
            ComponentName(this, CarWakeReceiver::class.java),
            if (wake) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
        state.value = Live(projection = coordinator.projection)
        if (!profilePaused) enqueue { maybeAuto() }
    }

    fun visible(show: Boolean) {
        screen = show
        if (show) {
            checkReminders()
            if (!profilePaused) enqueue { maybeAuto() }
        }
    }

    internal fun reminderPermissionGranted() = reminderNotifications.allowed()

    internal suspend fun evaluateReminders() {
        reminders.checkDue(reminderNotifications::allowed, reminderNotifications::post)
    }

    internal fun checkReminders() {
        scope.launch {
            try { evaluateReminders() } catch (e: CancellationException) { throw e } catch (_: Exception) {
                // The next foreground or scheduled check can retry after a transient failure.
            }
        }
    }

    private fun maybeAuto() {
        if (settings.auto && coordinator.projection == Projection.ON && owner == null && !pending) {
            if (coordinator.blocked) notice("blocked") else start("auto")
        }
    }

    fun wake(address: String) {
        if (profilePaused) return
        val config = settings
        if (Build.VERSION.SDK_INT > 30 || !config.auto || config.elm.isBlank() ||
            address.equals(config.elm, ignoreCase = true) ||
            config.carDevices.none { it.equals(address, ignoreCase = true) } || owner != null || pending) return
        log("wake")
        start("auto")
    }

    private fun permitted() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun start(action: String) {
        if (!BuildConfig.DEMO) trace.record("SESSION request=$action phase=${coordinator.phase} pending=$pending bluetoothPermission=${permitted()}")
        if (broken) return notice("storage")
        if (action == "stop") {
            enqueue { step(Input.Halt("stop")) }
            return
        }
        if (profilePaused) return
        if (pending || owner != null) return
        if (BuildConfig.DEMO) {
            if (action == "demo") {
                pending = true
                enqueue {
                    state.value = replay(repo)
                    pending = false
                }
            }
            return
        }
        if (action !in setOf("manual", "auto", "test")) return
        if (action == "auto" && (!settings.auto || Build.VERSION.SDK_INT >= 31 && !screen)) {
            return notice("background")
        }
        if (!permitted()) return notice("permission")
        if (settings.elm.isEmpty()) return notice("adapter")
        pending = true
        try {
            startForegroundService(Intent(this, RecordingService::class.java).setAction(action))
        } catch (_: SecurityException) {
            rejected("permission")
        } catch (_: IllegalStateException) {
            rejected("rejected")
        }
    }

    fun rejected(code: String) {
        pending = false
        notice(code)
    }

    fun attach(service: RecordingService, action: String) {
        if (broken || profilePaused) { service.stopSelf(); return }
        enqueue {
            pending = false
            if (owner != null) return@enqueue
            owner = service
            log("service")
            state.value = Live(projection = coordinator.projection, source = action)
            step(Input.Start(action))
            if (owner != null) timer = scope.launch {
                while (isActive) {
                    delay(500)
                    enqueue {
                        if (owner === service) {
                            service.keepAwake()
                            step(if (permitted()) Input.Tick else Input.Halt("permission"))
                        }
                    }
                }
            }
        }
    }

    fun detached(service: RecordingService) = enqueue {
        if (owner === service) step(Input.Halt("interrupted"))
    }

    private suspend fun release() {
        generation++
        timer?.cancel()
        odometerRequests = null
        collector?.cancelAndJoin()
        collector = null
        val service = owner
        owner = null
        pending = false
        service?.stopSelf()
    }

    internal suspend fun readFuelOdometer(): Long? {
        val requests = odometerRequests ?: return null
        val response = CompletableDeferred<Long?>()
        if (requests.trySend(response).isFailure) return null
        return try {
            withTimeoutOrNull(5_500) { response.await() }
        } finally {
            response.cancel()
        }
    }

    private suspend fun step(input: Input) {
        val utc = eventUtc
        val wasBlocked = coordinator.blocked
        val before = coordinator.phase
        val effects = coordinator.step(input, eventTime)
        if (before != coordinator.phase) trace.record("SESSION phase=$before -> ${coordinator.phase} mode=${coordinator.source}")
        if (wasBlocked != coordinator.blocked) prefs.edit().putBoolean("blocked", coordinator.blocked).apply()
        for (effect in effects) {
            writer.apply(effect, utc, coordinator.source)
            when (effect) {
                Effect.Connect -> collect()
                is Effect.Accept -> {
                    val (pid, value) = effect.reading
                    if (effect.first) log("first")
                    val old = state.value
                    state.value = old.copy(elm = "Підключено", message = "", lastUtc = utc,
                        values = old.values + (pid to value), errors = old.errors - pid)
                }
                is Effect.Event -> {
                    log(effect.reason)
                    state.value = state.value.copy(message = label(effect.reason),
                        values = emptyMap(), errors = emptySet())
                }
                is Effect.End -> {
                    release()
                    log("closed")
                    notice(effect.reason)
                    state.value = state.value.copy(elm = if (effect.reason == "test_ok") "Перевірку завершено" else "Не підключено")
                }
            }
        }
        state.value = state.value.copy(phase = coordinator.phase, projection = coordinator.projection)
        owner?.display(coordinator.phase)
    }

    private fun collect() {
        val token = ++generation
        val adapter = settings
        val ecu = EcuSelection()
        fun post(work: suspend () -> Unit) = enqueue { if (token == generation) work() }
        collector = scope.launch {
            var attempts = 0
            while (isActive) {
                attempts++
                val attempt = attempts
                val mode = if (adapter.elmBle) "BLE" else "Classic"
                val began = SystemClock.elapsedRealtime()
                fun record(message: String) = trace.record("session=$token attempt=$attempt +${SystemClock.elapsedRealtime() - began}ms $message")
                record("CONNECT transport=$mode mode=${coordinator.source}")
                post {
                    log("attempt")
                    state.value = state.value.copy(elm = "Підключення…")
                }
                val requests = Channel<CompletableDeferred<Long?>>(capacity = 1)
                val reason = try {
                    collectObd(this@PlayApp, adapter.elm, adapter.elmBle, ecu,
                        onSupported = { supported ->
                            odometerRequests = requests
                            record("ECU selected=${ecu.source}")
                            post {
                                state.value = state.value.copy(supported = supported, elm = "Підключено",
                                    values = emptyMap(), errors = emptySet())
                            }
                        },
                        onValue = { pid, value -> post { step(Input.Reading(pid, value)) } },
                        onError = { pid, code -> post {
                            if (pid !in state.value.errors) recordError(code)
                            state.value = state.value.copy(errors = state.value.errors + pid,
                                values = state.value.values - pid, message = label(code))
                        } },
                        onDiagnostic = { code, detail -> post {
                            log(code, detail)
                            if (detail == null) state.value = state.value.copy(elm = label(code), message = "")
                        } }, trace = ::record, odometerRequests = requests)
                    "link"
                } catch (e: CancellationException) {
                    record("CONNECT cancelled")
                    throw e
                } catch (e: ObdFailure) {
                    e.code
                } catch (_: SecurityException) {
                    "permission"
                } catch (error: Exception) {
                    record("CONNECT exception=${error.javaClass.simpleName}")
                    "link"
                } finally {
                    odometerRequests = null
                    requests.close()
                    requests.tryReceive().getOrNull()?.complete(null)
                }
                record("CONNECT ended reason=$reason")
                post {
                    recordError(reason)
                    state.value = state.value.copy(elm = "Немає зв’язку", values = emptyMap(), message = label(reason))
                    val starting = coordinator.phase == Phase.CONNECTING || coordinator.phase == Phase.TESTING
                    if (reason == "permission" || starting && (attempts >= 3 ||
                            reason in setOf("unsupported", "ble_profile", "unpaired", "bluetooth_off"))) step(Input.Halt(reason))
                    else step(Input.LinkLost(reason))
                }
                delay(3_000)
            }
        }
    }

    private suspend fun recordError(code: String) {
        log(code)
        writer.apply(Effect.Event(coordinator.offset(eventTime), "error", code), eventUtc, coordinator.source)
    }
}
