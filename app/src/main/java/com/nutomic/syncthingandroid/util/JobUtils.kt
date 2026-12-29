package com.nutomic.syncthingandroid.util

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Log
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
    fun runtime(context: Context) = context.getSharedPreferences("sync_runtime", Context.MODE_PRIVATE)
    private fun scheduler(context: Context) = context.getSystemService(JobScheduler::class.java)!!

    fun scheduleSyncTriggerServiceJob(context: Context, delayInSeconds: Int, startRun: Boolean) {
        schedule(context, WINDOW, SystemClock.elapsedRealtime() + delayInSeconds.coerceAtLeast(0) * 1000L, startRun)
    }

    fun scheduleSmart(context: Context, elapsed: Long) = schedule(context, SMART, elapsed, true)

    private fun schedule(context: Context, id: Int, elapsed: Long, start: Boolean) {
        val state = runtime(context)
        if (state.getBoolean(EXIT, false) || state.getBoolean(MODE, false) != (id == SMART)) return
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
            } else Log.w("SmartSync", "scheduler rejected job")
        } catch (_: IllegalStateException) {
            Log.w("SmartSync", "job quota unavailable")
        }
    }

    fun current(context: Context, params: JobParameters): Boolean {
        val state = runtime(context)
        return !state.getBoolean(EXIT, false) &&
            params.jobId == (if (state.getBoolean(MODE, false)) SMART else WINDOW) &&
            params.extras.getLong(TOKEN, -1) == state.getLong(TOKEN, 0L)
    }

    fun changeMode(context: Context, smart: Boolean) {
        cancelAllScheduledJobs(context)
        runtime(context).edit().putBoolean(MODE, smart).remove("window").apply()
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
        runtime(context).edit().putBoolean(EXIT, true).remove("window").remove(ONCE).apply()
        cancelAllScheduledJobs(context)
    }
}
