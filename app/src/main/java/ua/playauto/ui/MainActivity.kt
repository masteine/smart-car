package ua.playauto

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.math.roundToInt

private const val EXPORT_TRACE = 1001

class MainActivity : Activity() {
    internal val app get() = application as PlayApp
    internal lateinit var page: LinearLayout
    internal var scope = newScope()
    internal var update: (Live) -> Unit = {}
    internal var adapterPicker: AlertDialog? = null
    internal var mileageDialog: AlertDialog? = null
    internal val receipts by lazy { ReceiptFlow(this) }
    internal val maintenance by lazy { MaintenanceFlow(this) }
    internal lateinit var profileFiles: ProfileDataUi
        private set
    internal var mileageRange: Pair<LocalDate, LocalDate>? = null
    internal var statisticsFilter = StatisticsFilter.CURRENT
    private lateinit var root: LinearLayout
    private var tab = Tab.STATUS
    private var trip: Summary? = null
    private val activityScope = newScope()
    private var resumeForms: Job? = null
    private var formsVisible = false
    private var started = false

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profileFiles = (lastNonConfigurationInstance as? ProfileDataUi) ?: ProfileDataUi(app, savedInstanceState)
        profileFiles.attach(this)
        // The private receipt draft is authoritative after Android restores this Activity.
        if (savedInstanceState?.getBoolean("shareHandled") == true) receipts.markHandled(intent)
        tab = Tab.entries.getOrElse(savedInstanceState?.getInt("tab") ?: 0) { Tab.STATUS }
        savedInstanceState?.let { state ->
            val start = state.getString("mileageRangeStart")
            val end = state.getString("mileageRangeEnd")
            if (start != null && end != null) mileageRange = LocalDate.parse(start) to LocalDate.parse(end)
            val defaultFilter = if (mileageRange != null) StatisticsFilter.CUSTOM else StatisticsFilter.CURRENT
            statisticsFilter = StatisticsFilter.entries.getOrElse(state.getInt("statisticsFilter", defaultFilter.ordinal)) {
                defaultFilter
            }
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }
        window.statusBarColor = ink
        window.navigationBarColor = ink
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
        setContentView(root)
        var epoch = app.profileEpoch.value
        activityScope.launch {
            app.profileEpoch.collect { updated ->
                if (updated != epoch) {
                    epoch = updated
                    resumeForms?.cancel()
                    mileageDialog?.dismiss()
                    if (started) show(tab) else trip = null
                    synchronizeDrafts()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        app.visible(true)
        show(tab, trip)
    }

    override fun onResume() {
        super.onResume()
        formsVisible = true
        profileFiles.visible(true)
        resumeForms()
        app.checkReminders()
    }

    private suspend fun synchronizeDrafts(): Boolean {
        val revision = try {
            app.profileRevision()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return false
        }
        receipts.synchronizeProfile(revision)
        maintenance.synchronizeProfile(revision)
        return true
    }

    internal fun resumeForms() {
        if (!formsVisible) return
        resumeForms?.cancel()
        resumeForms = activityScope.launch {
            if (!synchronizeDrafts() || !formsVisible || profileFiles.active) return@launch
            resumeFormsAfterSync()
        }
    }

    private fun resumeFormsAfterSync() {
        receipts.visible(true)
        maintenance.visible(true)
        if (maintenance.active) {
            receiveShare(intent)
            maintenance.resume()
        } else {
            receipts.receive(intent)
            receipts.resume()
            maintenance.resume() // flush deferred M4 discards, independent from receipt drafts
        }
    }

    override fun onPause() {
        formsVisible = false
        resumeForms?.cancel()
        profileFiles.visible(false)
        receipts.visible(false)
        maintenance.visible(false)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (profileFiles.active && intent.action == Intent.ACTION_SEND) {
            receipts.markHandled(intent)
            android.widget.Toast.makeText(this, "Повторіть надсилання після завершення роботи з резервною копією.",
                android.widget.Toast.LENGTH_LONG).show()
        } else if (formsVisible) resumeForms()
    }

    private fun receiveShare(intent: Intent?) {
        if (maintenance.active && intent?.action == Intent.ACTION_SEND && !receipts.handled(intent)) {
            receipts.markHandled(intent)
            android.widget.Toast.makeText(this, "Спочатку завершіть або скасуйте чернетку ТО.", android.widget.Toast.LENGTH_LONG).show()
        } else receipts.receive(intent)
    }

    override fun onDestroy() {
        profileFiles.detach(isChangingConfigurations)
        activityScope.cancel()
        receipts.close()
        maintenance.close()
        super.onDestroy()
    }

    @Deprecated("Retains the document workflow across a configuration change")
    override fun onRetainNonConfigurationInstance(): Any = profileFiles

    override fun onStop() {
        started = false
        adapterPicker?.dismiss()
        mileageDialog?.dismiss()
        app.visible(false)
        scope.cancel()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        profileFiles.save(outState)
        outState.putBoolean("shareHandled", receipts.handled(intent))
        outState.putInt("tab", tab.ordinal)
        outState.putInt("statisticsFilter", statisticsFilter.ordinal)
        mileageRange?.let { (start, end) ->
            outState.putString("mileageRangeStart", start.toString())
            outState.putString("mileageRangeEnd", end.toString())
        }
        super.onSaveInstanceState(outState)
    }

    @android.annotation.SuppressLint("GestureBackNavigation") // Native dispatcher registered above on API 33+.
    @Deprecated("Handled by the system dispatcher on Android 13+")
    override fun onBackPressed() = back()

    private fun back() {
        when {
            trip != null -> show(Tab.HISTORY)
            tab != Tab.STATUS -> show(Tab.STATUS)
            else -> finish()
        }
    }

    internal fun focusStatistics() {
        if (tab != Tab.MILEAGE) show(Tab.MILEAGE)
    }

    internal fun show(next: Tab, detail: Summary? = null) {
        mileageDialog?.dismiss()
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + ExpectedProfileEpoch(app.profileEpoch.value))
        update = {}
        val transition = tab != next || trip != detail
        tab = next
        trip = detail
        root.removeAllViews()
        val header = row(root).apply { setPadding(dp(19), dp(12), dp(24), dp(12)) }
        header.addView(ImageView(this).apply { setImageResource(R.drawable.launcher) }, dp(34), dp(34))
        text(header, "PlayAuto", 23, snow, true, 1f).letterSpacing = -0.03f
        text(header, if (BuildConfig.DEMO) "ДЕМО" else "PASSAT", 12, if (BuildConfig.DEMO) mint else mist, true)
            .letterSpacing = 0.13f

        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(24))
        }
        scroll.addView(page)
        divider(root)
        val nav = row(root)
        listOf(Tab.STATUS, Tab.HISTORY, Tab.MILEAGE, Tab.SETTINGS).forEach { destination ->
            val color = if (destination == tab) mint else mist
            val item = column(nav, 1f).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(66)
                setPadding(dp(3), dp(8), dp(3), dp(8))
                background = ripple(ink)
                isSelected = destination == tab
                isFocusable = true
                contentDescription = destination.title
                setOnClickListener { show(destination) }
            }
            item.addView(TabIcon(this, destination, color), dp(24), dp(24))
            space(item, 4)
            val compact = resources.configuration.screenWidthDp <= 340
            val label = if (compact && destination == Tab.SETTINGS) "Налашт." else destination.title
            text(item, label, if (compact) 11 else 12, color, true).gravity = Gravity.CENTER
        }
        when (tab) {
            Tab.STATUS -> dashboard()
            Tab.HISTORY -> if (detail == null) history() else details(detail)
            Tab.SETTINGS -> settingsPage()
            Tab.MILEAGE -> mileagePage()
        }
        scope.launch { app.live.collect { update(it) } }
        if (transition) {
            scroll.alpha = 0f
            scroll.translationY = dp(8).toFloat()
            scroll.animate().alpha(1f).translationY(0f).setDuration(180).start()
        }
    }

    @Suppress("DEPRECATION")
    internal fun chooseTraceFile() {
        val name = "PlayAuto-${java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.txt"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain")
            .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, name)
        try {
            startActivityForResult(intent, EXPORT_TRACE)
        } catch (_: android.content.ActivityNotFoundException) {
            info("Збереження недоступне", "На телефоні немає системного засобу вибору файлів.")
        }
    }

    @Deprecated("Activity result for the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == EXPORT_TRACE && resultCode == RESULT_OK) data?.data?.let(app::exportTrace)
        if (requestCode == RECEIPT_PICK) receipts.picked(if (resultCode == RESULT_OK) data?.data else null)
        if (requestCode == MAINTENANCE_PICK) maintenance.picked(if (resultCode == RESULT_OK) data?.data else null)
        profileFiles.picked(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == REMINDER_PERMISSION) {
            app.checkReminders()
            show(Tab.MILEAGE)
            return
        }
        permissionResult(code, results)
    }

    internal fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
    internal fun row(parent: LinearLayout) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        parent.addView(this, -1, -2)
    }
    internal fun column(parent: LinearLayout, weight: Float = 0f) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        parent.addView(this, LinearLayout.LayoutParams(if (weight > 0) 0 else -1, -2, weight))
    }
    internal fun text(parent: LinearLayout, value: String, size: Int = 15, color: Int = snow,
                      bold: Boolean = false, weight: Float = 0f) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        typeface = if (bold) medium else Typeface.DEFAULT
        includeFontPadding = false
        val width = when {
            weight > 0 -> 0
            parent.orientation == LinearLayout.VERTICAL -> -1
            else -> -2
        }
        parent.addView(this, LinearLayout.LayoutParams(width, -2, weight))
    }
    internal fun space(parent: LinearLayout, height: Int) = parent.addView(View(this), 1, dp(height))
    internal fun divider(parent: LinearLayout) = parent.addView(View(this).apply { setBackgroundColor(rule) }, -1, dp(1))
    internal fun ripple(fill: Int) = RippleDrawable(ColorStateList.valueOf(0x448baeb9),
        GradientDrawable().apply { setColor(fill); cornerRadius = dp(14).toFloat() }, null)

    internal fun button(parent: LinearLayout, name: String, primary: Boolean = false, click: () -> Unit): TextView {
        space(parent, 12)
        return text(parent, name, 16, if (primary) ink else snow, true).apply {
            minimumHeight = dp(52)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = ripple(if (primary) mint else panel)
            setOnClickListener { click() }
        }
    }

    internal fun heading(name: String) {
        text(page, name, 28, snow, true).isAccessibilityHeading = true
        space(page, 12)
    }
    internal fun section(name: String) {
        space(page, 22)
        divider(page)
        space(page, 18)
        text(page, name, 19, snow, true).isAccessibilityHeading = true
        space(page, 8)
    }
    internal fun info(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("Гаразд", null).show()
    }
}
