package com.nutomic.syncthingandroid.service

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.IBinder
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.nutomic.syncthingandroid.util.PreferenceManager

import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.util.logVerbose

class QuickSettingsTileSchedule : TileService(), ServiceConnection, SyncthingService.OnServiceStateChangeListener {

    // Nullable on purpose: TileService can be destroyed without ever receiving
    // onStartListening, so onDestroy must tolerate unset fields.
    private var preferences: SharedPreferences? = null
    private var syncthingService: SyncthingService? = null
    private var tilesAvailableState = Tile.STATE_INACTIVE
    private var bound = false

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, pref ->
        if (pref == Constants.PREF_BTNSTATE_FORCE_START_STOP ||
            pref == Constants.PREF_RUN_ON_TIME_SCHEDULE || pref == Constants.PREF_SYNC_DURATION_MINUTES ||
            pref == SmartPreferences.ENABLED || pref == null
        ) {
            refreshTile()
        }
    }

    override fun onDestroy() {
        logV("onDestroy()")
        detach()
        super.onDestroy()
    }

    override fun onStopListening() {
        detach()
        super.onStopListening()
    }

    private fun detach() {
        syncthingService?.let {
            it.unregisterOnServiceStateChangeListener(this)
            syncthingService = null
        }
        preferences?.unregisterOnSharedPreferenceChangeListener(prefListener)
        preferences = null
        if (!bound) return
        bound = false
        try {
            unbindService(this)
        } catch (e: IllegalArgumentException) {
            logV("Service not bound or already unbound")
        } catch (e: IllegalStateException) {
            logV("Service not bound or already unbound")
        }
    }

    override fun onStartListening() {
        logV("onStartListening()")
        if (qsTile != null) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(application)
            preferences = prefs
            prefs.registerOnSharedPreferenceChangeListener(prefListener)

            if (!bound && SyncthingService.isRunning) {
                try {
                    val bindIntent = Intent(application, SyncthingService::class.java)
                    // Expanding Quick Settings must not create a monitoring service after exit.
                    bound = bindService(bindIntent, this, 0)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to bind to SyncthingService", e)
                }
            }

            refreshTile()
        }
        super.onStartListening()
    }

    override fun onClick() {
        val tile = qsTile ?: return
        if (tile.state == Tile.STATE_UNAVAILABLE || setTileUnavailable()) {
            return
        }
        RunConditionEvents.fireSyncTrigger(beginActiveTimeWindow = true)
    }

    private fun refreshTile() {
        if (setTileUnavailable()) {
            return
        }
        updateTile(tilesAvailableState)
    }

    private fun setTileUnavailable(): Boolean {
        val tile = qsTile ?: return false
        val prefs = preferences ?: return true

        val syncthingRunning = SyncthingService.isRunning

        // Disable tile if app is not running, schedule is off, or syncthing is force-started/stopped.
        if (syncthingRunning &&
            !prefs.getBoolean(SmartPreferences.ENABLED, false) &&
            prefs.getBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, false) &&
            prefs.getInt(
                Constants.PREF_BTNSTATE_FORCE_START_STOP,
                Constants.BTNSTATE_NO_FORCE_START_STOP
            ) == Constants.BTNSTATE_NO_FORCE_START_STOP
        ) {
            return false
        }

        updateTile(Tile.STATE_UNAVAILABLE)
        return true
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        logV("onServiceConnected(ComponentName=$name, IBinder=$service)")
        if (!bound) return
        val syncthingService = (service as SyncthingServiceBinder).service
        this.syncthingService = syncthingService
        syncthingService.registerOnServiceStateChangeListener(this)
    }

    override fun onServiceDisconnected(componentName: ComponentName) {
        syncthingService = null
        updateTile(Tile.STATE_UNAVAILABLE)
    }

    private fun updateTile(newState: Int) {
        val tile = qsTile ?: return
        val label = if (newState == Tile.STATE_INACTIVE || newState == Tile.STATE_ACTIVE) {
            getString(
                R.string.qs_schedule_label_minutes,
                preferences?.getString(Constants.PREF_SYNC_DURATION_MINUTES, "5")?.toIntOrNull() ?: 5
            )
        } else {
            getString(R.string.qs_schedule_disabled)
        }
        if (newState == tile.state && label == tile.label) return
        tile.state = newState
        tile.label = label

        tile.updateTile()
    }

    override fun onServiceStateChange(currentState: SyncthingService.State) {
        logV("onServiceStateChange: $currentState")

        tilesAvailableState = Tile.STATE_INACTIVE
        if (currentState == SyncthingService.State.STARTING || currentState == SyncthingService.State.ACTIVE) {
            tilesAvailableState = Tile.STATE_ACTIVE
        }
        refreshTile()
    }

    private fun logV(logMessage: String) = logVerbose(TAG, ENABLE_VERBOSE_LOG, logMessage)

    companion object {
        private const val TAG = "QuickSettingsTileSchedule"
        private const val ENABLE_VERBOSE_LOG = false
    }
}
