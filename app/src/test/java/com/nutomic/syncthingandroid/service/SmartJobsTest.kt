package com.nutomic.syncthingandroid.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Intent
import android.os.PersistableBundle
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.receiver.BootReceiver
import com.nutomic.syncthingandroid.util.JobUtils
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowSystemClock

/** Use the Android scheduler shadow and real monitor. Only the OS-created parameters are faked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SyncthingApp::class, shadows = [ShadowContentResolverWithSyncObserver::class])
class SmartJobsTest {
    private val app: SyncthingApp = ApplicationProvider.getApplicationContext()
    private val jobs = app.getSystemService(JobScheduler::class.java)!!
    private val prefs = app.preferences
    private val runtime = JobUtils.runtime(app)
    private val decisions = mutableListOf<Boolean>()
    private var monitor: RunConditionMonitor? = null
    private val controller = Robolectric.buildService(SyncTriggerJobService::class.java)
    private val trigger get() = controller.get()

    @Before
    fun setUp() {
        // AndroidX's receiver permission is self-granted by the OS on install.
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        runtime.edit().clear().commit()
        prefs.edit().clear().commit()
        controller.create()
    }

    @After
    fun tearDown() {
        monitor?.shutdown()
        controller.destroy()
        JobUtils.cancelAllScheduledJobs(app)
        jobs.cancel(OTHER_JOB)
    }

    private fun observe() = RunConditionMonitor(
        app,
        object : RunConditionMonitor.OnShouldRunChangedListener {
            override fun onShouldRunDecisionChanged(shouldRun: Boolean) { decisions += shouldRun }
        },
        object : RunConditionMonitor.OnSyncPreconditionChangedListener {
            override fun onSyncPreconditionChanged(runConditionMonitor: RunConditionMonitor) = Unit
        },
    ).also { monitor = it }

    private fun parameters(id: Int, extras: PersistableBundle): JobParameters {
        val params = mock<JobParameters>()
        whenever(params.jobId).thenReturn(id)
        whenever(params.extras).thenReturn(PersistableBundle(extras))
        return params
    }

    private fun current(id: Int): JobParameters =
        parameters(id, checkNotNull(jobs.getPendingJob(id)).extras)

    private fun force(state: Int) {
        prefs.edit().putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, state).commit()
        monitor?.updateShouldRunDecision()
    }

    @Test
    fun modeRoundTrip_preservesFixedScheduleAndInvalidatesBothGenerations() {
        val monitor = observe()
        assertFalse(SmartPreferences.read(prefs).enabled)
        assertTrue(jobs.allPendingJobs.isEmpty())
        assertNull(monitor.smart)
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putString(Constants.PREF_SYNC_DURATION_MINUTES, "7")
            .putString(Constants.PREF_SLEEP_INTERVAL_MINUTES, "75")
            .putLong(Constants.PREF_LAST_RUN_TIME, SystemClock.elapsedRealtime()).commit()
        monitor.updateShouldRunDecision()
        val window = current(JobUtils.WINDOW)
        assertTrue(JobUtils.current(app, window))
        assertFalse(JobUtils.current(app, parameters(JobUtils.WINDOW, PersistableBundle())))
        prefs.edit().putBoolean(SmartPreferences.ENABLED, true).commit()
        monitor.updateShouldRunDecision()
        assertNull(jobs.getPendingJob(JobUtils.WINDOW))
        assertFalse(JobUtils.current(app, window))
        assertFalse(trigger.onStartJob(window))
        assertNull(shadowOf(app).nextStartedService)

        // Exercise the actual JobScheduler boundary while the app monitor has no service owner.
        JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime() + 60_000)
        val first = current(JobUtils.SMART)
        JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime() + 30_000)
        JobUtils.scheduleSyncTriggerServiceJob(app, 1, true)
        assertFalse(JobUtils.current(app, first))
        val latest = current(JobUtils.SMART)
        assertTrue(JobUtils.current(app, latest))
        assertEquals(listOf(JobUtils.SMART), jobs.allPendingJobs.map { it.id })

        ShadowSystemClock.advanceBy(Duration.ofHours(3))
        prefs.edit().putBoolean(SmartPreferences.ENABLED, false).commit()
        monitor.updateShouldRunDecision()
        assertFalse(JobUtils.current(app, latest))
        assertFalse(trigger.onStartJob(latest))
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(prefs.getBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, false))
        assertEquals("7", prefs.getString(Constants.PREF_SYNC_DURATION_MINUTES, null))
        assertEquals("75", prefs.getString(Constants.PREF_SLEEP_INTERVAL_MINUTES, null))
        val restored = jobs.allPendingJobs.single()
        assertEquals(JobUtils.WINDOW, restored.id)
        assertEquals(1, restored.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
        assertTrue(restored.minLatencyMillis > 0)
        assertTrue(decisions.isEmpty())
    }

    @Test
    fun coldWindowJob_handsOffBeforeMonitorExists_andMonitorRearmsOnlyEnd() {
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true).commit()
        JobUtils.scheduleSyncTriggerServiceJob(app, 0, true)
        val begin = current(JobUtils.WINDOW)
        assertFalse(trigger.onStartJob(begin))
        assertFalse(trigger.onStopJob(begin))
        assertEquals(SyncthingService.ACTION_JOB, shadowOf(app).nextStartedService?.action)
        assertTrue(runtime.getBoolean("window", false))
        observe()
        assertFalse(runtime.contains("window"))
        assertFalse(JobUtils.current(app, begin))
        val end = jobs.allPendingJobs.single()
        assertEquals(JobUtils.WINDOW, end.id)
        assertEquals(0, end.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
        assertTrue(end.minLatencyMillis > 0)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun coldSmartJob_isSynchronousAndStaleReplayCannotStartForegroundServiceTwice() {
        prefs.edit().putBoolean(SmartPreferences.ENABLED, true).commit()
        JobUtils.changeMode(app, true)
        JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime())
        val params = current(JobUtils.SMART)
        assertFalse(SyncthingService.isRunning)
        assertFalse(trigger.onStartJob(params))
        assertFalse(trigger.onStopJob(params))
        val start = checkNotNull(shadowOf(app).nextStartedService)
        assertEquals(SyncthingService.ACTION_JOB, start.action)
        assertEquals(SyncthingService::class.java.name, start.component?.className)
        assertTrue(runtime.getBoolean("pending", false))
        assertFalse(trigger.onStartJob(params))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun forceStopWinsOverBothJobsAndFollowRespectsCurrentNetwork() {
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true).commit()
        val observer = observe()
        force(Constants.BTNSTATE_FORCE_START)
        assertEquals(listOf(true), decisions)
        force(Constants.BTNSTATE_FORCE_STOP)
        assertEquals(listOf(true, false), decisions)
        assertFalse(trigger.onStartJob(current(JobUtils.WINDOW)))
        assertFalse(runtime.contains("window"))
        prefs.edit().putBoolean(SmartPreferences.ENABLED, true).commit()
        observer.updateShouldRunDecision()
        JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime())
        assertFalse(trigger.onStartJob(current(JobUtils.SMART)))
        assertNull(shadowOf(app).nextStartedService)
        force(Constants.BTNSTATE_NO_FORCE_START_STOP)
        assertFalse(observer.stillAllowed())
        assertEquals(listOf(true, false), decisions)
    }

    @Test
    fun explicitExitInvalidatesAllSyncWorkButLeavesUnrelatedJobsAlone() {
        val other = JobInfo.Builder(OTHER_JOB, ComponentName(app, SyncTriggerJobService::class.java))
            .setMinimumLatency(60_000).build()
        jobs.schedule(other)
        prefs.edit().putBoolean(SmartPreferences.ENABLED, true)
            .putBoolean(Constants.PREF_START_SERVICE_ON_BOOT, true).commit()
        JobUtils.changeMode(app, true)
        JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime() + 30_000)
        val obsolete = current(JobUtils.SMART)
        JobUtils.deferOnce(app)
        runtime.edit().putBoolean("window", true).commit()
        JobUtils.exit(app)
        assertTrue(runtime.getBoolean(JobUtils.EXIT, false))
        assertFalse(runtime.contains(JobUtils.ONCE))
        assertFalse(runtime.contains("window"))
        assertFalse(trigger.onStartJob(obsolete))
        JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime() + 1_000)
        assertEquals(listOf(OTHER_JOB), jobs.allPendingJobs.map { it.id })
        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        BootReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowOf(app).nextStartedService)
    }

    private companion object {
        const val OTHER_JOB = 901
    }
}
