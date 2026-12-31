package com.nutomic.syncthingandroid.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.nutomic.syncthingandroid.service.AppPrefs
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.util.JobUtils

class BootReceiver : BroadcastReceiver() {

    /**
     * For testing purposes:
     * adb root & adb shell am broadcast -a android.intent.action.BOOT_COMPLETED
     */
    override fun onReceive(context: Context, intent: Intent) {
        val bootCompleted = intent.action == Intent.ACTION_BOOT_COMPLETED
        val packageReplaced = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!bootCompleted && !packageReplaced) {
            return
        }

        // BOOT_COMPLETED is delivered after unlock. Never read credential-protected
        // preferences in an earlier package callback.
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
        JobUtils.checkBoot(context)
        val state = JobUtils.runtime(context)
        if (!AppPrefs.getStartServiceOnBoot(context) || state.getBoolean(JobUtils.EXIT, false) ||
            bootCompleted && state.getBoolean(JobUtils.BOOT_HANDLED, false)) return
        try {
            startServiceCompat(context)
            if (bootCompleted) state.edit { putBoolean(JobUtils.BOOT_HANDLED, true) }
        } catch (_: IllegalStateException) {
            android.util.Log.i("SmartSync", "boot deferred")
        } catch (_: SecurityException) {
            android.util.Log.i("SmartSync", "boot permission unavailable")
        }
    }

    companion object {
        /**
         * Starts the service as a foreground service so it may also be started from the
         * background (boot, package replacement, broadcast automation).
         */
        fun startServiceCompat(context: Context) {
            if (JobUtils.runtime(context).getBoolean(JobUtils.EXIT, false)) return
            ContextCompat.startForegroundService(
                context,
                Intent(context, SyncthingService::class.java),
            )
        }
    }
}
