package com.nutomic.syncthingandroid.service

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.util.JobUtils

class SyncTriggerJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (!JobUtils.current(this, params)) return false
        val prefs = (application as SyncthingApp).preferences
        val smart = SmartPreferences.read(prefs).enabled
        if (smart != (params.jobId == JobUtils.SMART)) return false
        if (!smart && !prefs.getBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, false)) return false
        if (prefs.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, 0) == Constants.BTNSTATE_FORCE_STOP)
            return false
        Log.i("SmartSync", "job")
        val begin = params.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW) == 1
        // Record the handoff before attempting an FGS start. No collector is needed.
        val runtime = JobUtils.runtime(this)
        runtime.edit().putLong(JobUtils.TOKEN, params.extras.getLong(JobUtils.TOKEN) + 1).apply()
        if (!smart) runtime.edit().putBoolean("window", begin).apply()
        if (SyncthingService.dispatchJob()) return false
        if (smart) runtime.edit().putBoolean("pending", true).apply()
        try {
            ContextCompat.startForegroundService(this, Intent(this, SyncthingService::class.java)
                .setAction(SyncthingService.ACTION_JOB))
        } catch (_: IllegalStateException) {
            Log.i("SmartSync", "job deferred by system")
        } catch (_: SecurityException) {
            Log.i("SmartSync", "job deferred by permissions")
        }
        return false
    }

    override fun onStopJob(params: JobParameters) = false
}
