package com.nutomic.syncthingandroid.util

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.widget.Toast

import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

import com.nutomic.syncthingandroid.R

object PermissionUtil {

    private const val TAG = "PermissionUtil"

    fun requiresLocalNetworkPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
            context.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.CINNAMON_BUN

    fun haveLocalNetworkPermission(context: Context): Boolean =
        !requiresLocalNetworkPermission(context) ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_LOCAL_NETWORK,
            ) == PackageManager.PERMISSION_GRANTED

    // A denied request is optional: remote synchronization can still work.
    // Re-offer after a previously observed grant is revoked, but not every launch.
    private const val LOCAL_NETWORK_PROMPTED = "local_network_permission_prompted"

    fun shouldOfferLocalNetworkPermission(context: Context): Boolean {
        if (!requiresLocalNetworkPermission(context)) return false
        val prefs = context.getSharedPreferences("runtime_permission_prompts", Context.MODE_PRIVATE)
        if (haveLocalNetworkPermission(context)) {
            if (prefs.contains(LOCAL_NETWORK_PROMPTED)) {
                prefs.edit().remove(LOCAL_NETWORK_PROMPTED).apply()
            }
            return false
        }
        return !prefs.getBoolean(LOCAL_NETWORK_PROMPTED, false)
    }

    fun markLocalNetworkPermissionOffered(context: Context) {
        context.getSharedPreferences("runtime_permission_prompts", Context.MODE_PRIVATE)
            .edit().putBoolean(LOCAL_NETWORK_PROMPTED, true).apply()
    }

    fun openAppPermissionSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun haveStoragePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val permissionState = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            return permissionState == PackageManager.PERMISSION_GRANTED
        }
        return Environment.isExternalStorageManager()
    }

    fun requestStoragePermission(activity: Activity, requestCode: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                requestCode
            )
            return
        }

        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
        intent.data = Uri.parse("package:" + activity.packageName)
        try {
            val componentName = intent.resolveActivity(activity.packageManager)
            if (componentName != null) {
                // Launch "Allow all files access?" dialog.
                activity.startActivity(intent)
                return
            } else {
                Log.w(TAG, "Request all files access not supported")
            }
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Request all files access not supported", e)
        }
        // Some devices don't support this request.
        Toast.makeText(activity, R.string.dialog_all_files_access_not_supported, Toast.LENGTH_LONG).show()
    }
}
