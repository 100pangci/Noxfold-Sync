package com.nutomic.syncthingandroid.ui.screens.folder

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import android.widget.Toast
import java.io.IOException
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RestApi
import com.nutomic.syncthingandroid.service.SafBridge
import com.nutomic.syncthingandroid.service.RunConditionEvents
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.ui.nav.AppNavigator
import com.nutomic.syncthingandroid.ui.nav.mergeEditedModel
import com.nutomic.syncthingandroid.util.ConfigRouter
import com.nutomic.syncthingandroid.util.deepCopy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Save/delete actions of the folder edit screen, ported from FolderActivity.onSave/showDeleteDialog.
 */
internal object FolderEditActions {

    private const val TAG = "FolderEditScreen"

    fun save(
        scope: CoroutineScope,
        context: Context,
        navigator: AppNavigator,
        configRouter: ConfigRouter,
        api: RestApi?,
        preferences: SharedPreferences,
        folder: Folder,
        baseFolder: Folder?,
        folderUri: Uri?,
        needsUpdate: Boolean,
        ignoreListNeedsUpdate: Boolean,
        ignoreListText: String,
        deviceStates: List<DeviceShareState>,
        customSyncConditions: Boolean,
        runScript: Boolean,
        isCreate: Boolean,
        isSaving: Boolean,
        setSaving: (Boolean) -> Unit,
        onValidationError: (Int) -> Unit,
    ) {
        if (isSaving) {
            Log.v(TAG, "onSave: save already in progress")
            return
        }

        // Validate fields.
        if (folder.id.isNullOrEmpty()) {
            onValidationError(com.nutomic.syncthingandroid.R.string.folder_id_required)
            return
        }
        if (folder.label.isNullOrEmpty()) {
            onValidationError(com.nutomic.syncthingandroid.R.string.folder_label_required)
            return
        }
        if (folder.path.isNullOrEmpty()) {
            onValidationError(com.nutomic.syncthingandroid.R.string.folder_path_required)
            return
        }

        setSaving(true)

        if (isCreate) {
            preferences.edit().putBoolean(
                Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id),
                runScript
            ).apply()
            Log.v(TAG, "onSave: Adding folder with ID = '" + folder.id + "'")
            val capturedUri = folderUri
            val capturedPath = folder.path
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        if (!preCreateFolderStruct(context, capturedUri, capturedPath)) {
                            throw IOException("Could not create folder marker structure")
                        }
                        if (ignoreListText.isNotBlank()) {
                            // A new folder remains paused until Syncthing has acknowledged both
                            // the folder config and its ignore rules. No timer can race the first
                            // scan; a failed rule POST leaves the configured folder paused.
                            val pausedFolder = deepCopy(folder).apply { paused = true }
                            configRouter.addFolderAndWait(api, pausedFolder)
                            configRouter.postFolderIgnoreListAndWait(
                                api, folder, ignoreListText.split("\n").toTypedArray()
                            )
                            configRouter.updateFolderAndWait(api, folder)
                        } else {
                            configRouter.addFolderAndWait(api, folder)
                        }
                    }

                    RunConditionEvents.fireSyncTrigger(beginActiveTimeWindow = true)
                    setSaving(false)
                    navigator.navigateBack()
                } catch (e: Exception) {
                    Log.e(TAG, "onSave: Failed to create folder or save ignore rules", e)
                    setSaving(false)
                    Toast.makeText(context, R.string.create_folder_failed, Toast.LENGTH_LONG).show()
                }
            }
            return
        }

        // Edit mode.
        if (!needsUpdate) {
            navigator.navigateBack()
            return
        }

        val baseline = baseFolder
        if (baseline == null) {
            // Without the pre-edit model we cannot tell which fields came from
            // the user and which may have changed on the server while suspended.
            setSaving(false)
            Toast.makeText(context, R.string.state_loading, Toast.LENGTH_SHORT).show()
            return
        }

        Log.v(TAG, "onSave: Updating folder with ID = '" + folder.id + "'")
        scope.launch {
            try {
                val (latest, liveDevices) = withContext(Dispatchers.IO) {
                    val latestFolder = configRouter.getFolders(api)
                        .firstOrNull { it.id == baseline.id }
                    val needsDeviceLookup = deviceStates.any { it.touched && it.shared }
                    val devices = if (needsDeviceLookup) {
                        configRouter.getDevices(api, false)
                    } else {
                        emptyList()
                    }
                    latestFolder to devices
                }
                if (latest == null) {
                    setSaving(false)
                    Toast.makeText(context, R.string.state_loading, Toast.LENGTH_SHORT).show()
                    return@launch
                }

                val merged = mergeEditedModel(
                    baseline = baseline,
                    edited = folder,
                    latest = latest,
                    preserveLatest = setOf("devices"),
                )
                // Only apply rows the user deliberately changed. Untouched
                // shares come from the just-loaded latest Folder, so additions
                // made while this editor was suspended are retained.
                for (state in deviceStates) {
                    if (!state.touched) continue
                    if (state.shared) {
                        val device = liveDevices.firstOrNull {
                            it.deviceID == state.device.deviceID
                        } ?: continue
                        merged.addDevice(com.nutomic.syncthingandroid.model.SharedWithDevice().apply {
                            deviceID = device.deviceID
                            introducedBy = device.introducedBy
                        })
                        merged.getDevice(device.deviceID)?.let {
                            it.encryptionPassword = state.password
                        }
                    } else {
                        merged.removeDevice(state.device.deviceID)
                    }
                }

                if (ignoreListNeedsUpdate) {
                    configRouter.postFolderIgnoreList(
                        api, merged, ignoreListText.split("\n").toTypedArray()
                    )
                }
                configRouter.editFolderAndWait(api, merged, folder.paused.takeIf { it != baseline.paused })
                preferences.edit().putBoolean(
                    Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(merged.id),
                    runScript
                ).putBoolean(
                    Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                        Constants.PREF_OBJECT_PREFIX_FOLDER + merged.id
                    ),
                    customSyncConditions
                ).apply()
                setSaving(false)
                navigator.navigateBack()
            } catch (e: kotlinx.coroutines.CancellationException) {
                setSaving(false)
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "onSave: Failed to load latest folder config", e)
                setSaving(false)
                Toast.makeText(context, R.string.state_loading, Toast.LENGTH_SHORT).show()
            }
        }
    }

    suspend fun delete(
        configRouter: ConfigRouter,
        api: RestApi?,
        preferences: SharedPreferences,
        folderId: String,
        folderPath: String,
        safBridge: SafBridge,
        navigator: AppNavigator,
    ) {
        configRouter.removeFolderAndWait(api, folderId)
        // Only discard the persisted mapping and working tree after the core/config.xml has
        // confirmed the folder removal. A REST failure therefore leaves both sides intact.
        withContext(Dispatchers.IO) { safBridge.unregister(folderPath) }
        if (folderId == Constants.syncthingCameraFolderId) {
            preferences.edit().putBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false).apply()
        }
        navigator.navigateBack()
    }
}
