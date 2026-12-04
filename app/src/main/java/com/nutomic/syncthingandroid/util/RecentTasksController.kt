package com.nutomic.syncthingandroid.util

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.util.Log
import com.nutomic.syncthingandroid.service.Constants

/** Changes only recents visibility, never task contents or the sync service lifecycle. */
class RecentTasksController(
    private val app: Application,
    private val preferences: SharedPreferences,
) : Application.ActivityLifecycleCallbacks, SharedPreferences.OnSharedPreferenceChangeListener {
    fun start() {
        app.registerActivityLifecycleCallbacks(this)
        preferences.registerOnSharedPreferenceChangeListener(this)
        reconcile()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        if (key == null || key == Constants.PREF_HIDE_FROM_RECENTS) reconcile()
    }

    private fun reconcile() {
        val hide = preferences.getBoolean(Constants.PREF_HIDE_FROM_RECENTS, false)
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val tasks = try {
            manager.appTasks.orEmpty()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot enumerate recent tasks", e)
            return
        }
        tasks.forEach { task ->
            try {
                val info = task.taskInfo ?: return@forEach
                val base = info.baseIntent ?: return@forEach
                val root = base.component ?: info.baseActivity ?: return@forEach
                if (root.packageName != app.packageName) return@forEach
                val activity = app.packageManager.getActivityInfo(root, 0)
                val exclude = hide || (activity.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0
                val excluded = (base.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0
                if (exclude != excluded) task.setExcludeFromRecents(exclude)
            } catch (e: Exception) {
                Log.w(TAG, "Cannot update recent task", e)
            }
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = reconcile()
    override fun onActivityResumed(activity: Activity) = reconcile()
    override fun onActivityStopped(activity: Activity) = reconcile()
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object { const val TAG = "RecentTasksController" }
}
