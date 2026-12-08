package ua.playauto

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingServiceTest {
    @Test fun waitingSurvivesActivityClosureAndNotificationStopsService() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as PlayApp
        assumeTrue(app.settings.elm.isEmpty() && app.live.value.projection != Projection.ON)
        if (Build.VERSION.SDK_INT >= 31)
            inst.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33)
            inst.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val before = runBlocking { app.repo.history().first() }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.startForegroundService(Intent(it, RecordingService::class.java).setAction("auto"))
            }
            await(app, Phase.WAITING)
        }
        assertEquals(Phase.WAITING, app.live.value.phase)
        stopFromNotification(app)
        assertEquals(before, runBlocking { app.repo.history().first() })
    }

    @Test fun configuredCarDevicesWakeRecordingOnlyWhenAutomaticConnectionIsEnabled() {
        assumeTrue(Build.VERSION.SDK_INT <= 30)
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as PlayApp
        val original = app.settings
        assumeTrue(original.elm.isEmpty())
        val projection = runBlocking {
            withTimeoutOrNull(10_000) { app.live.first { it.projection != Projection.UNKNOWN }.projection }
        }
        assertEquals(Projection.OFF, projection)
        val car = "02:00:00:00:00:01"
        val bridge = "02:00:00:00:00:02"
        val elm = "02:00:00:00:00:03"
        val receiver = ComponentName(app, CarWakeReceiver::class.java)
        val before = runBlocking { app.repo.history().first() }
        try {
            inst.runOnMainSync {
                app.getSharedPreferences("recorder", Context.MODE_PRIVATE).edit()
                    .remove("carDevices").putString("car", car).apply()
                assertEquals(setOf(car), app.settings.carDevices)
                val config = app.settings.copy(elm = elm, carDevices = setOf(car, bridge, elm), auto = false)
                app.configure(config)
                assertEquals(setOf(car, bridge), app.settings.carDevices)
                assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, app.packageManager.getComponentEnabledSetting(receiver))
                val journal = app.journal()
                app.wake(car)
                assertEquals(journal, app.journal())

                app.configure(app.settings.copy(auto = true))
                assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, app.packageManager.getComponentEnabledSetting(receiver))
                app.wake(elm)
                app.wake("02:00:00:00:00:04")
                assertEquals(journal, app.journal())
            }
            for (device in listOf(car, bridge)) {
                inst.runOnMainSync { app.wake(device) }
                assertEquals("auto", await(app, Phase.WAITING).source)
                stopFromNotification(app)
            }
            assertEquals(before, runBlocking { app.repo.history().first() })
        } finally {
            inst.runOnMainSync { app.start("stop") }
            await(app, Phase.IDLE)
            inst.runOnMainSync { app.configure(original) }
        }
    }

    private fun await(app: PlayApp, phase: Phase) = runBlocking {
        withTimeout(10_000) { app.live.first { it.phase == phase } }
    }

    private fun stopFromNotification(app: PlayApp) {
        val manager = app.getSystemService(NotificationManager::class.java)
        // The phase is delivered in-process; NotificationManager publishes asynchronously.
        // Consecutive wake/stop cycles must allow the next foreground notification to appear.
        val notification = runBlocking {
            withTimeout(10_000) {
                var active = manager.activeNotifications.firstOrNull { it.id == 1 }
                while (active == null) {
                    delay(25)
                    active = manager.activeNotifications.firstOrNull { it.id == 1 }
                }
                active.notification
            }
        }
        notification.actions.single().actionIntent.send()
        await(app, Phase.IDLE)
    }
}
