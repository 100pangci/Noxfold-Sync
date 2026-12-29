package com.nutomic.syncthingandroid.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.nutomic.syncthingandroid.service.AppPrefs
import com.nutomic.syncthingandroid.service.SyncthingService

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

        // Check if we should (re)start now.
        if (!AppPrefs.getStartServiceOnBoot(context)) {
            return
        }

        if (com.nutomic.syncthingandroid.util.JobUtils.runtime(context).getBoolean("exit", false)) return
        try {
            startServiceCompat(context)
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
            ContextCompat.startForegroundService(
                context,
                Intent(context, SyncthingService::class.java),
            )
        }
    }
}
