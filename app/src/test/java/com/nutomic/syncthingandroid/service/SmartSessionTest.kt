package com.nutomic.syncthingandroid.service

import android.Manifest
import android.app.job.JobScheduler
import android.content.Intent
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.util.JobUtils
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Use the real Android monitor, timers, XML scope and backup store with a controllable core. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SyncthingApp::class, shadows = [ShadowContentResolverWithSyncObserver::class])
class SmartSessionTest {
    private val app: SyncthingApp = ApplicationProvider.getApplicationContext()
    private val controller = Robolectric.buildService(SyncthingService::class.java)
    private val service get() = controller.get()
    private val main = shadowOf(Looper.getMainLooper())
    private val prefs = app.preferences
    private val decisions = mutableListOf<Boolean>()
    private lateinit var monitor: RunConditionMonitor
    private var samples = 0

    @Before fun setup() {
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE,
            "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app.getSystemService(ConnectivityManager::class.java)!!).setActiveNetworkInfo(null)
        prefs.edit().clear().putString(Constants.PREF_LOCAL_DEVICE_ID, "local")
            .putBoolean(SmartPreferences.ENABLED, true)
            .putBoolean(Constants.PREF_RUN_IN_FLIGHT_MODE, true).commit()
        JobUtils.runtime(app).edit().clear().commit()
        battery(80)
        Constants.getConfigFile(app).writeText("""
            <configuration version="37">
              <folder id="a" path="/fixture" type="sendreceive" fsWatcherEnabled="false">
                <device id="peer"/>
              </folder>
              <device id="peer"><address>dynamic</address></device>
              <gui enabled="true" tls="true"><address>127.0.0.1:8384</address><apikey>test</apikey></gui>
              <options><listenAddress>tcp://:22000</listenAddress></options>
            </configuration>
        """.trimIndent())
        controller.create()
        monitor = RunConditionMonitor(service,
            object : RunConditionMonitor.OnShouldRunChangedListener {
                override fun onShouldRunDecisionChanged(shouldRun: Boolean) {
                    decisions.add(shouldRun)
                    state(if (shouldRun) SyncthingService.State.STARTING else SyncthingService.State.DISABLED)
                    if (!shouldRun) ReflectionHelpers.setField(service, "api", null)
                }
            },
            object : RunConditionMonitor.OnSyncPreconditionChangedListener {
                override fun onSyncPreconditionChanged(runConditionMonitor: RunConditionMonitor) = Unit
            })
    }

    private fun state(state: SyncthingService.State) = ReflectionHelpers.setField(service, "currentState", state)
    private fun battery(level: Int) {
        app.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, level)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING))
    }

    @After fun cleanup() {
        if (::monitor.isInitialized) monitor.shutdown()
        ReflectionHelpers.setField(service, "api", null)
        controller.destroy()
        JobUtils.cancelAllScheduledJobs(app)
    }

    private fun awaitIo(done: () -> Boolean) {
        // XML parsing and the SAF barrier use real IO. Never wait on wall time for policy timers.
        repeat(300) {
            main.idleFor(Duration.ofMillis(5))
            if (done()) return
            Thread.sleep(10)
        }
        error("no handoff, decisions=$decisions observations=$samples reason=${monitor.getRunDecisionExplanation()}")
    }

    private fun ready(): RestApi {
        val api = mock<RestApi>()
        runBlocking {
            whenever(api.smartProbe()).thenAnswer {
                samples++
                SmartEvidence(SmartEvidence.State.COMPLETE)
            }
        }
        whenever(api.folders).thenReturn(emptyList())
        whenever(api.getDevices(false)).thenReturn(emptyList())
        ReflectionHelpers.setField(service, "api", api)
        state(SyncthingService.State.ACTIVE)
        monitor.smart!!.ready(api)
        return api
    }

    @Test fun repeatedRequestsMergeAndNewWorkAt59SecondsCancelsOldStop() {
        repeat(5) { monitor.requestOnce() }
        awaitIo { decisions == listOf(true) }
        ready()
        awaitIo { samples > 0 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(59))
        monitor.smart!!.change()
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(true), decisions)
        awaitIo { samples >= 2 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(61))
        awaitIo { decisions.lastOrNull() == false }
        assertEquals(listOf(true, false), decisions)
        assertFalse(JobUtils.runtime(app).getBoolean("pending", true))
        assertEquals(listOf(JobUtils.SMART), app.getSystemService(JobScheduler::class.java)!!.allPendingJobs.map { it.id })
    }

    @Test fun forceStopDuringStartupRejectsLateReadyAndManualWake() {
        monitor.requestOnce()
        awaitIo { decisions.isNotEmpty() }
        prefs.edit().putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_FORCE_STOP).commit()
        monitor.smart!!.ready(mock())
        monitor.requestOnce()
        main.idleFor(Duration.ofMinutes(20))
        assertEquals(listOf(true, false), decisions)
        assertTrue(JobUtils.runtime(app).getBoolean("pending", false))
        assertFalse(monitor.smart!!.active)
    }

    @Test fun remoteCheckAfterSleepNeedsNoLocalWrites() {
        main.idleFor(Duration.ofSeconds(8))
        awaitIo { decisions == listOf(true) }
        ready()
        awaitIo { samples > 0 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(61))
        awaitIo { decisions == listOf(true, false) }
        main.idleFor(Duration.ofMinutes(29))
        assertEquals(listOf(true, false), decisions)
        main.idleFor(Duration.ofMinutes(1))
        awaitIo { decisions == listOf(true, false, true) }
        assertTrue(monitor.smart!!.active)
        assertEquals(1, app.getSystemService(JobScheduler::class.java)!!.allPendingJobs.size)
    }

    @Test fun startupTimeoutKeepsPendingAndSuppressesLateApi() {
        monitor.requestOnce()
        awaitIo { decisions == listOf(true) }
        main.idleFor(Duration.ofSeconds(181))
        awaitIo { decisions == listOf(true, false) }
        monitor.smart!!.ready(mock())
        assertTrue(JobUtils.runtime(app).getBoolean("pending", false))
        main.idleFor(Duration.ofMinutes(4))
        assertEquals(listOf(true, false), decisions)
        assertFalse(monitor.smart!!.active)
    }

    @Test fun rootFallbackCannotAcknowledgeProtectedShares() {
        monitor.requestOnce()
        awaitIo { decisions == listOf(true) }
        prefs.edit().putBoolean(Constants.PREF_RUN_AS_ROOT, true).commit()
        AppPrefs.setLastCoreRunAsRoot(prefs, false)
        ready()
        awaitIo { samples > 0 && monitor.smart!!.phase == SmartPolicy.Phase.VERIFY }
        main.idleFor(Duration.ofSeconds(61))
        awaitIo { decisions == listOf(true, false) }
        val runtime = JobUtils.runtime(app)
        assertTrue(runtime.getBoolean("rootDenied", false))
        assertTrue(runtime.getBoolean("pending", false))
        main.idleFor(Duration.ofMinutes(7))
        awaitIo { runtime.getInt("failures", 0) >= 2 }
        assertEquals(listOf(true, false), decisions)
    }

    @Test fun blockedBatteryDoesNotPromoteManualToForce() {
        battery(10)
        main.idle()
        monitor.requestOnce()
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(decisions.isEmpty())
        assertFalse(monitor.smart!!.once)
        assertEquals(0, prefs.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, 0))
    }
}
