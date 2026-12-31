package com.nutomic.syncthingandroid.util

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import com.nutomic.syncthingandroid.service.ConditionalPauses
import com.nutomic.syncthingandroid.service.ConfigBackupTransactions
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW
import com.nutomic.syncthingandroid.service.SyncTriggerJobService

object JobUtils {
    const val WINDOW = 0 // Retain the installed component and replace unversioned jobs on upgrade.
    const val SMART = 1
    const val TOKEN = "token"
    const val EXIT = "exit"
    const val ONCE = "once"
    const val MODE = "smart"
    const val DUE = "due"
    const val WINDOW_START = "windowStart"
    const val WINDOW_ACTIVE = "windowActive"
    const val BOOT_HANDLED = "bootHandled"
    private const val BOOT = "bootCount"
    private const val ELAPSED = "observedElapsed"
    private const val SCHEDULE_CONFIG = "scheduleConfig"
    fun runtime(context: Context) = context.getSharedPreferences("sync_runtime", Context.MODE_PRIVATE)
    private fun scheduler(context: Context) = context.getSystemService(JobScheduler::class.java)!!

    internal fun bootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: SecurityException) {
        -1
    }

    /**
     * A broadcast alone cannot disprove an exit on this boot. Use a monotonic clock
     * rollback as positive evidence on builds that hide BOOT_COUNT. Calendar edits
     * are irrelevant. Older builds may have recorded only the smart policy's boot.
     */
    @Synchronized
    fun checkBoot(context: Context) {
        val state = runtime(context)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // If the process died after the import committed but before the monitor
        // resumed, the previous configuration's scheduled callbacks are stale.
        val config = prefs.getString(ConditionalPauses.CONFIG_EPOCH, null)
        val imported = config != state.getString(SCHEDULE_CONFIG, null) &&
            !ConfigBackupTransactions.ImportJournal(context.filesDir).pending
        val current = bootCount(context)
        val previous = state.getInt(BOOT, state.getInt("boot", -1))
        val now = SystemClock.elapsedRealtime()
        val rebooted = if (current >= 0 && previous >= 0) current != previous
            else now < state.getLong(ELAPSED, 0)
        val edit = state.edit().putLong(ELAPSED, now)
        edit.putInt(BOOT, current)
        if (rebooted || imported) {
            cancelAllScheduledJobs(context)
            edit.remove(ONCE).remove("window").remove(WINDOW_START).remove(WINDOW_ACTIVE)
                .remove("boot").remove("checked").remove("starts").remove("retry").remove("failures")
                .remove("targets").remove("fresh").remove("partial")
            if (rebooted) edit.remove(EXIT).remove(BOOT_HANDLED)
            if (imported) {
                edit.putString(SCHEDULE_CONFIG, config).remove("pending").remove("rootDenied")
                prefs.edit { putLong(Constants.PREF_LAST_RUN_TIME, now) }
            } else prefs.edit { remove(Constants.PREF_LAST_RUN_TIME) }
        }
        edit.apply()
    }

    /** Called by a foreground activity, never by a service callback or a broadcast. */
    fun opened(context: Context) {
        checkBoot(context)
        runtime(context).edit { remove(EXIT) }
    }

    fun scheduleSyncTriggerServiceJob(context: Context, delayInSeconds: Int, startRun: Boolean) {
        schedule(context, WINDOW, SystemClock.elapsedRealtime() + delayInSeconds.coerceAtLeast(0) * 1000L, startRun)
    }

    fun scheduleSmart(context: Context, elapsed: Long) = schedule(context, SMART, elapsed, true)

    fun scheduleWindow(context: Context, elapsed: Long, start: Boolean) = schedule(context, WINDOW, elapsed, start)

    /** Recover a removed window job on the next ordinary condition notification. */
    fun windowPending(context: Context): Boolean {
        val pending = scheduler(context).getPendingJob(WINDOW) ?: return false
        return pending.extras.getLong(TOKEN, -1) == runtime(context).getLong(TOKEN, 0)
    }

    private fun schedule(context: Context, id: Int, elapsed: Long, start: Boolean): Boolean {
        val state = runtime(context)
        if (state.getBoolean(EXIT, false) || state.getBoolean(MODE, false) != (id == SMART)) return false
        val token = state.getLong(TOKEN, 0L) + 1L
        val extras = PersistableBundle().apply {
            putLong(TOKEN, token)
            putLong(DUE, elapsed)
            putInt(EXTRA_BEGIN_ACTIVE_TIME_WINDOW, if (start) 1 else 0)
        }
        val info = JobInfo.Builder(id, ComponentName(context, SyncTriggerJobService::class.java))
            .setExtras(extras)
            .setMinimumLatency((elapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            .build()
        try {
            if (scheduler(context).schedule(info) == JobScheduler.RESULT_SUCCESS) {
                state.edit().putLong(TOKEN, token).apply()
                return true
            } else Log.w("SmartSync", "scheduler rejected job")
        } catch (_: IllegalStateException) {
            Log.w("SmartSync", "job quota unavailable")
        } catch (_: SecurityException) {
            Log.w("SmartSync", "scheduler unavailable")
        }
        return false
    }

    fun current(context: Context, params: JobParameters): Boolean {
        val state = runtime(context)
        return !state.getBoolean(EXIT, false) &&
            params.jobId == (if (state.getBoolean(MODE, false)) SMART else WINDOW) &&
            params.extras.getLong(TOKEN, -1) == state.getLong(TOKEN, 0L)
    }

    fun changeMode(context: Context, smart: Boolean) {
        cancelAllScheduledJobs(context)
        runtime(context).edit {
            putBoolean(MODE, smart)
            remove("window")
            remove(WINDOW_START)
            remove(WINDOW_ACTIVE)
        }
    }

    fun cancelAllScheduledJobs(context: Context) {
        val state = runtime(context)
        state.edit().putLong(TOKEN, state.getLong(TOKEN, 0L) + 1L).apply()
        scheduler(context).cancel(WINDOW)
        scheduler(context).cancel(SMART)
    }

    fun deferOnce(context: Context) {
        runtime(context).edit().putBoolean(ONCE, true).apply()
    }

    fun exit(context: Context) {
        checkBoot(context)
        runtime(context).edit {
            putBoolean(EXIT, true)
            remove("window")
            remove(ONCE)
            remove(WINDOW_START)
            remove(WINDOW_ACTIVE)
        }
        cancelAllScheduledJobs(context)
    }
}
