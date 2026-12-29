package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.util.JobUtils
import com.nutomic.syncthingandroid.util.PermissionUtil
import com.nutomic.syncthingandroid.util.PreferenceManager

/** A momentary action. Listening must never bind to or start the foreground service. */
class QuickSettingsTileSyncOnce : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        requestSyncOnce(this)
    }
}

internal fun requestSyncOnce(context: Context) {
    val preferences = PreferenceManager.getDefaultSharedPreferences(context)
    val force = preferences.getInt(
        Constants.PREF_BTNSTATE_FORCE_START_STOP,
        Constants.BTNSTATE_NO_FORCE_START_STOP,
    )
    val message = when {
        JobUtils.runtime(context).getBoolean(JobUtils.EXIT, false) -> R.string.smart_blocked
        force == Constants.BTNSTATE_FORCE_STOP -> R.string.qs_forced_to_stop
        !PermissionUtil.haveStoragePermission(context) -> R.string.grant_storage_permission
        else -> {
            val intent = Intent(context, SyncthingService::class.java)
                .setAction(SyncthingService.ACTION_SYNC_ONCE)
            val dispatched = try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (_: IllegalStateException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (dispatched) return // The service reports the result using the latest conditions.
            JobUtils.deferOnce(context)
            R.string.smart_incomplete
        }
    }
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
