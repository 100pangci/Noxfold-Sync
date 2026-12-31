package com.nutomic.syncthingandroid.service

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.util.JobUtils

class SyncTriggerJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean = handoff(params) {
        ContextCompat.startForegroundService(this, it)
    }

    /** Finish the job synchronously. A denied foreground start leaves one durable
     * request for the next legal entry point, without holding the OS job open. */
    internal fun handoff(params: JobParameters, start: (Intent) -> Unit): Boolean {
        JobUtils.checkBoot(this)
        if (!JobUtils.current(this, params)) return false
        val runtime = JobUtils.runtime(this)
        val token = params.extras.getLong(JobUtils.TOKEN) + 1
        val handoff = runtime.edit().putLong(JobUtils.TOKEN, token)
        val prefs = (application as SyncthingApp).preferences
        val smart = SmartPreferences.read(prefs).enabled
        if (smart != (params.jobId == JobUtils.SMART) ||
            !smart && !prefs.getBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, false) ||
            prefs.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, 0) == Constants.BTNSTATE_FORCE_STOP) {
            handoff.apply()
            return false
        }
        Log.i("SmartSync", "job")
        val begin = params.extras.getInt(RunConditionEvents.EXTRA_BEGIN_ACTIVE_TIME_WINDOW) == 1
        if (!smart) handoff.putBoolean("window", begin)
        handoff.apply()
        if (SyncthingService.dispatchJob(token)) return false
        if (smart) runtime.edit().putBoolean("pending", true).apply()
        try {
            start(Intent(this, SyncthingService::class.java)
                .setAction(SyncthingService.ACTION_JOB).putExtra(JobUtils.TOKEN, token))
        } catch (_: IllegalStateException) {
            Log.i("SmartSync", "job deferred by system")
        } catch (_: SecurityException) {
            Log.i("SmartSync", "job deferred by permissions")
        }
        return false
    }

    override fun onStopJob(params: JobParameters) = false
}
