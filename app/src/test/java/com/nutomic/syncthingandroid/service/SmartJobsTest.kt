package com.nutomic.syncthingandroid.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.Service
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.PersistableBundle
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.receiver.BootReceiver
import com.nutomic.syncthingandroid.receiver.AppConfigReceiver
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
    fun anAcceptedColdJobCannotReviveAServiceAfterExit() {
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        Constants.getConfigFile(app).writeText("<configuration><gui/><options/></configuration>")
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putString(Constants.PREF_LOCAL_DEVICE_ID, "local").commit()
        JobUtils.scheduleSyncTriggerServiceJob(app, 0, true)
        assertFalse(trigger.onStartJob(current(JobUtils.WINDOW)))
        val job = checkNotNull(shadowOf(app).nextStartedService)
        val owner = Robolectric.buildService(SyncthingService::class.java).create()
        try {
            val service = owner.get()
            assertEquals(Service.START_STICKY, service.onStartCommand(job, 0, 1))
            assertFalse(runtime.contains("window"))
            assertEquals(0, jobs.allPendingJobs.single().extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
            JobUtils.exit(app)
            listOf(null, job, Intent(), Intent(SyncthingService.ACTION_RESTART),
                Intent(SyncthingService.ACTION_SYNC_ONCE)).forEachIndexed { index, intent ->
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, index + 2))
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(runtime.getBoolean(JobUtils.EXIT, false))
            assertFalse(service.coreBusy)
            assertTrue(jobs.allPendingJobs.isEmpty())
        } finally {
            owner.destroy()
        }
    }

    @Test
    fun removedWindowIsRearmedAndQuotaRejectionStillEndsTheActivePhase() {
        val now = SystemClock.elapsedRealtime()
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putLong(Constants.PREF_LAST_RUN_TIME, now)
            .putString(Constants.PREF_SYNC_DURATION_MINUTES, "3")
            .putString(Constants.PREF_SLEEP_INTERVAL_MINUTES, "1").commit()
        val observer = observe()
        val obsolete = current(JobUtils.WINDOW)
        jobs.cancel(JobUtils.WINDOW)
        observer.updateShouldRunDecision()
        assertFalse(JobUtils.current(app, obsolete))
        assertEquals(now + 60_000, jobs.allPendingJobs.single().extras.getLong(JobUtils.DUE))
        jobs.cancel(JobUtils.WINDOW)
        shadowOf(jobs).failOnJob(JobUtils.WINDOW)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        observer.updateShouldRunDecision()
        assertTrue(runtime.getBoolean(JobUtils.WINDOW_ACTIVE, false))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(3))
        assertFalse(runtime.getBoolean(JobUtils.WINDOW_ACTIVE, true))
        assertTrue(jobs.allPendingJobs.isEmpty())
    }

    @Test
    fun disabledAutostartAndLockedUserDoNotReadmitAnExitedService() {
        val user = shadowOf(app.getSystemService(UserManager::class.java)!!)
        for (smart in listOf(false, true)) {
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 13)
            prefs.edit().putBoolean(SmartPreferences.ENABLED, smart)
                .putBoolean(Constants.PREF_START_SERVICE_ON_BOOT, false)
                .putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_FORCE_STOP).commit()
            JobUtils.changeMode(app, smart)
            JobUtils.exit(app)
            runtime.edit().putLong("checked", 1234L).putLong("retry", 9000L)
                .putString("starts", "11,20").putBoolean("pending", true).commit()
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 14)
            user.setUserUnlocked(false)
            BootReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertTrue(runtime.getBoolean(JobUtils.EXIT, false))
            user.setUserUnlocked(true)
            BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            BootReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertNull(shadowOf(app).nextStartedService)
            assertFalse(runtime.contains(JobUtils.EXIT))
            assertFalse(runtime.contains("checked"))
            assertFalse(runtime.contains("retry"))
            assertFalse(runtime.contains("starts"))
            assertTrue(runtime.getBoolean("pending", false))
            JobUtils.opened(app)
            assertEquals(Constants.BTNSTATE_FORCE_STOP, prefs.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, 0))
        }
    }

    @Test
    fun unavailableBootCountNeedsPositiveEvidenceAndDeniedBootStartCanRecover() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        prefs.edit().putBoolean(Constants.PREF_START_SERVICE_ON_BOOT, true).commit()
        JobUtils.exit(app)
        val receiver = BootReceiver()
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(runtime.getBoolean(JobUtils.EXIT, false))
        assertNull(shadowOf(app).nextStartedService)
        runtime.edit().putLong("observedElapsed", SystemClock.elapsedRealtime() + 90_000).commit()
        var attempts = 0
        val denied = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent): ComponentName {
                attempts++
                throw IllegalStateException("Background start denied")
            }
        }
        receiver.onReceive(denied, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(runtime.getBoolean(JobUtils.EXIT, false))
        assertFalse(runtime.getBoolean(JobUtils.BOOT_HANDLED, false))
        assertEquals(1, attempts)
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(SyncthingService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun processRecreationAndLateCallbacksRemainBlockedUntilTheUserReopens() {
        for (smart in listOf(false, true)) {
            prefs.edit().putBoolean(SmartPreferences.ENABLED, smart)
                .putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
                .putBoolean(Constants.PREF_BROADCAST_SERVICE_CONTROL, true).commit()
            JobUtils.changeMode(app, smart)
            JobUtils.exit(app)
            val closed = observe()
            closed.jobFired()
            AppConfigReceiver().onReceive(app, Intent(app.packageName + ".action.START"))
            closed.updateShouldRunDecision()
            assertNull(closed.smart)
            assertTrue(jobs.allPendingJobs.isEmpty())
            assertTrue(decisions.isEmpty())
            assertTrue(runtime.getBoolean(JobUtils.EXIT, false))
            assertNull(shadowOf(app).nextStartedService)
            closed.shutdown()
            JobUtils.opened(app)
            closed.jobFired()
            assertTrue(decisions.isEmpty())
            val reopened = observe()
            assertEquals(listOf(true), decisions)
            force(Constants.BTNSTATE_FORCE_STOP)
            assertEquals(listOf(true, false), decisions)
            JobUtils.exit(app)
            JobUtils.opened(app)
            reopened.updateShouldRunDecision()
            assertEquals(listOf(true, false), decisions)
            reopened.shutdown()
            decisions.clear()
        }
    }

    @Test
    fun rejectedColdHandoffKeepsExactlyOneRequestAndInvalidatesDelivery() {
        for (smart in listOf(false, true)) {
            prefs.edit().putBoolean(SmartPreferences.ENABLED, smart)
                .putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true).commit()
            JobUtils.changeMode(app, smart)
            if (smart) JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime())
            else JobUtils.scheduleSyncTriggerServiceJob(app, 0, true)
            val job = current(if (smart) JobUtils.SMART else JobUtils.WINDOW)
            var starts = 0
            repeat(3) {
                assertFalse(trigger.handoff(job) {
                    starts++
                    if (smart) throw SecurityException("Denied") else throw IllegalStateException("Denied")
                })
            }
            assertEquals(1, starts)
            assertTrue(runtime.getBoolean(if (smart) "pending" else "window", false))
            assertFalse(JobUtils.current(app, job))
            assertFalse(trigger.onStopJob(job))
            assertNull(shadowOf(app).nextStartedService)
            if (!smart) {
                val observer = observe()
                assertFalse(runtime.contains("window"))
                assertEquals(0, jobs.allPendingJobs.single().extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
                observer.shutdown()
            }
        }
    }

    @Test
    fun shortenSleepLengthenRunRecreateAndFollowPreservePhaseAnchor() {
        val start = SystemClock.elapsedRealtime()
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putString(Constants.PREF_SYNC_DURATION_MINUTES, "10")
            .putLong(Constants.PREF_LAST_RUN_TIME, start).commit()
        val first = observe()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(21))
        prefs.edit().putString(Constants.PREF_SLEEP_INTERVAL_MINUTES, "20").commit()
        val activeSince = SystemClock.elapsedRealtime()
        assertEquals(activeSince + 10 * 60000L, jobs.allPendingJobs.single().extras.getLong(JobUtils.DUE))
        force(Constants.BTNSTATE_FORCE_START)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        force(Constants.BTNSTATE_FORCE_STOP)
        prefs.edit().putString(Constants.PREF_SYNC_DURATION_MINUTES, "30").commit()
        val expected = activeSince + 30 * 60000L
        assertEquals(expected, jobs.allPendingJobs.single().extras.getLong(JobUtils.DUE))
        val stale = current(JobUtils.WINDOW)
        first.shutdown()
        val second = observe()
        assertEquals(expected, jobs.allPendingJobs.single().extras.getLong(JobUtils.DUE))
        assertFalse(JobUtils.current(app, stale))
        force(Constants.BTNSTATE_NO_FORCE_START_STOP)
        assertEquals(expected, jobs.allPendingJobs.single().extras.getLong(JobUtils.DUE))
        ShadowSystemClock.advanceBy(Duration.ofHours(12))
        second.updateShouldRunDecision()
        val awakened = jobs.allPendingJobs.single()
        assertEquals(1, awakened.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
        assertEquals(SystemClock.elapsedRealtime() + 20 * 60000L, awakened.extras.getLong(JobUtils.DUE))
    }

    @Test
    fun replacementCommittedBeforeProcessDeathInvalidatesColdJobsWithoutAReboot() {
        for (smart in listOf(false, true)) {
            prefs.edit().putBoolean(SmartPreferences.ENABLED, smart)
                .putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true).commit()
            JobUtils.changeMode(app, smart)
            if (smart) JobUtils.scheduleSmart(app, SystemClock.elapsedRealtime())
            else JobUtils.scheduleSyncTriggerServiceJob(app, 0, true)
            val job = current(if (smart) JobUtils.SMART else JobUtils.WINDOW)
            runtime.edit().putLong("retry", 2000).putLong("checked", 42)
                .putString("targets", "old").putBoolean(JobUtils.ONCE, true).commit()
            prefs.edit().putString(ConditionalPauses.CONFIG_EPOCH, "new-$smart").commit()
            assertFalse(trigger.onStartJob(job))
            assertNull(shadowOf(app).nextStartedService)
            assertTrue(jobs.allPendingJobs.isEmpty())
            assertFalse(runtime.contains(JobUtils.ONCE))
            assertFalse(runtime.contains("retry"))
            assertFalse(runtime.contains("checked"))
            assertFalse(runtime.contains("targets"))
            assertFalse(JobUtils.current(app, job))
        }
    }

    @Test
    fun wallClockNotificationAndStaleLegacyTimestampDoNotMoveElapsedDeadline() {
        val now = SystemClock.elapsedRealtime()
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putLong(Constants.PREF_LAST_RUN_TIME, now).commit()
        val first = observe()
        val original = current(JobUtils.WINDOW)
        prefs.edit().putLong(Constants.PREF_LAST_RUN_TIME, Long.MAX_VALUE).commit()
        app.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED))
        first.updateShouldRunDecision()
        assertTrue(JobUtils.current(app, original))
        first.shutdown()
        observe()
        assertEquals(now + 60 * 60_000, jobs.allPendingJobs.single().extras.getLong(JobUtils.DUE))
    }

    @Test
    fun successfulImportAndRepeatedModeTogglesOnlyArmTheNewInterval() {
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putLong(Constants.PREF_LAST_RUN_TIME, SystemClock.elapsedRealtime()).commit()
        val observer = observe()
        repeat(3) {
            val obsolete = current(JobUtils.WINDOW)
            ShadowSystemClock.advanceBy(Duration.ofMinutes(61))
            prefs.edit().putBoolean(SmartPreferences.ENABLED, true).commit()
            assertNull(jobs.getPendingJob(JobUtils.WINDOW))
            prefs.edit().putBoolean(SmartPreferences.ENABLED, false).commit()
            JobUtils.deferOnce(app)
            runtime.edit().putBoolean("window", true).commit()
            observer.imported()
            assertFalse(runtime.contains(JobUtils.ONCE))
            assertFalse(runtime.contains("window"))
            assertFalse(trigger.onStartJob(obsolete))
            assertNull(shadowOf(app).nextStartedService)
            val next = jobs.allPendingJobs.single()
            assertEquals(1, next.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
            assertEquals(SystemClock.elapsedRealtime() + 60 * 60000L, next.extras.getLong(JobUtils.DUE))
        }
        assertNull(observer.smart)
    }

    @Test
    fun exitExpiresOnlyOnARealNewBootWithAutostart() {
        for (smart in listOf(false, true)) {
            prefs.edit().putBoolean(SmartPreferences.ENABLED, smart)
                .putBoolean(Constants.PREF_START_SERVICE_ON_BOOT, true).commit()
            JobUtils.changeMode(app, smart)
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 5)
            JobUtils.exit(app)
            val receiver = BootReceiver()
            receiver.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertNull(shadowOf(app).nextStartedService)
            Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 6)
            receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals(SyncthingService::class.java.name,
                shadowOf(app).nextStartedService?.component?.className)
            assertFalse(runtime.getBoolean(JobUtils.EXIT, false))
            receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertNull(shadowOf(app).nextStartedService)
        }
    }

    @Test
    fun lengthenSleepReplacesTheJobFromOriginalWindowStartAndRejectsLateOldJob() {
        val start = SystemClock.elapsedRealtime()
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putLong(Constants.PREF_LAST_RUN_TIME, start).commit()
        val observer = observe()
        val old = current(JobUtils.WINDOW)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(20))
        prefs.edit().putString(Constants.PREF_SLEEP_INTERVAL_MINUTES, "180").commit()
        observer.updateShouldRunDecision()
        assertEquals(start + 180 * 60000L, jobs.allPendingJobs.single().extras.getLong(JobUtils.DUE))
        assertFalse(JobUtils.current(app, old))
        ShadowSystemClock.advanceBy(Duration.ofMinutes(40))
        assertFalse(trigger.onStartJob(old))
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(runtime.contains("window"))
    }

    @Test
    fun shorteningActiveWindowPastExpirySchedulesOneSleepFromNow() {
        prefs.edit().putBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, true)
            .putString(Constants.PREF_SYNC_DURATION_MINUTES, "90")
            .putLong(Constants.PREF_LAST_RUN_TIME, SystemClock.elapsedRealtime()).commit()
        val observer = observe()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(60))
        observer.updateShouldRunDecision()
        val old = current(JobUtils.WINDOW)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(20))
        prefs.edit().putString(Constants.PREF_SYNC_DURATION_MINUTES, "5").commit()
        observer.updateShouldRunDecision()
        observer.updateShouldRunDecision()
        val job = jobs.allPendingJobs.single()
        assertEquals(1, job.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW))
        assertEquals(SystemClock.elapsedRealtime() + 60 * 60000L, job.extras.getLong(JobUtils.DUE))
        assertFalse(JobUtils.current(app, old))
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
