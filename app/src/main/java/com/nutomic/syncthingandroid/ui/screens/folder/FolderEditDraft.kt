package com.nutomic.syncthingandroid.ui.screens.folder

import android.net.Uri
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.util.draftJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * Serialized form of an unsaved folder-edit draft, stored in app-private
 * storage and referenced by UUID in saved instance state so process death does
 * not discard the user's input
 * (see [com.nutomic.syncthingandroid.ui.nav.EditStateStore.snapshot] and
 * EditDraftPersistence.kt).
 *
 * Fields that can be re-derived are deliberately not persisted:
 *  - `canWriteToPath` is measured again after restore (the write probe),
 *  - `groupOptions` is loaded from the live config,
 *  - `isSaving` always resets to false (the save coroutine died with the
 *    process, the restored draft must allow saving again).
 *
 * The device share list IS persisted: toggling a share off and on again
 * re-adds the device to `folder.devices` with an empty encryption password,
 * so only the in-memory list still carries the original one. `ignoreListLoaded`
 * is persisted too, so a restored editor knows whether the saved text is a
 * faithful copy of the configured rules or still has to be fetched.
 */
@Serializable
internal data class FolderEditSnapshot(
    val folder: Folder,
    val baselineFolder: Folder? = null,
    val folderUri: String? = null,
    val needsUpdate: Boolean = false,
    val ignoreListNeedsUpdate: Boolean = false,
    val ignoreListLoaded: Boolean = false,
    val ignoreListText: String = "",
    val deviceStates: List<DeviceShareSnapshot> = emptyList(),
    val customSyncConditions: Boolean = false,
    val runScript: Boolean = false,
)

/**
 * Serialized share state of one device in the folder editor.
 *
 * Only the fields the share row displays (id/name/group) are kept instead of
 * the whole Device model: share rows need no other config data, and keeping
 * snapshots compact reduces private-file reads and writes. The live Device
 * objects come back with the editor's first config reload; saving this draft
 * uses the whole Folder object, never these minimal ones.
 */
@Serializable
internal data class DeviceShareSnapshot(
    val deviceId: String,
    val deviceName: String = "",
    val deviceGroup: String = "",
    val shared: Boolean,
    val encryptionPassword: String,
    val touched: Boolean = false,
)

/** Minimal device for display before the live config arrives. */
internal fun DeviceShareSnapshot.toDevice(): Device =
    Device(deviceID = deviceId, name = deviceName, group = deviceGroup)

/**
 * Encodes the holder for saved instance state. Returns null until the
 * one-shot init has read the model, the run-script/custom-sync-condition
 * prefs and the pending notification share (see
 * [FolderEditStateHolder.initialized]); a draft persisted earlier would freeze
 * defaults for those and, once restored, skip the init that fills them.
 * The slower tail (ignore rules, write probe) is safe to capture incomplete:
 * restore re-fetches/re-measures it.
 */
internal fun encodeFolderDraft(holder: FolderEditStateHolder): String? {
    if (!holder.initialized) return null
    val folder = holder.folder ?: return null
    return draftJson.encodeToString(
        FolderEditSnapshot(
            folder = folder,
            baselineFolder = holder.baseFolder,
            folderUri = holder.folderUri?.toString(),
            needsUpdate = holder.needsUpdate,
            ignoreListNeedsUpdate = holder.ignoreListNeedsUpdate,
            ignoreListLoaded = holder.ignoreListLoaded,
            ignoreListText = holder.ignoreListText,
            deviceStates = holder.deviceStates.map {
                DeviceShareSnapshot(
                    deviceId = it.device.deviceID,
                    deviceName = it.device.name,
                    deviceGroup = it.device.group,
                    shared = it.shared,
                    encryptionPassword = it.password,
                    touched = it.touched,
                )
            },
            customSyncConditions = holder.customSyncConditions,
            runScript = holder.runScript,
        )
    )
}

/**
 * Rebuilds a holder from saved instance state. The editor's one-shot init
 * short-circuits on `folder != null`, so the restored draft is shown as-is;
 * [FolderEditStateHolder.restoredFromState] tells the screen to verify the
 * folder still exists, re-measure the write access and re-fetch the ignore
 * rules when they were never loaded.
 */
internal fun decodeFolderDraft(text: String): FolderEditStateHolder {
    val snapshot = draftJson.decodeFromString<FolderEditSnapshot>(text)
    return FolderEditStateHolder().apply {
        folder = snapshot.folder
        baseFolder = snapshot.baselineFolder
        folderUri = snapshot.folderUri?.let(Uri::parse)
        needsUpdate = snapshot.needsUpdate
        ignoreListNeedsUpdate = snapshot.ignoreListNeedsUpdate
        ignoreListText = snapshot.ignoreListText
        ignoreListLoaded = snapshot.ignoreListLoaded
        deviceStates = snapshot.deviceStates.map {
            DeviceShareState(
                device = it.toDevice(),
                shared = it.shared,
                password = it.encryptionPassword,
                touched = it.touched,
            )
        }
        customSyncConditions = snapshot.customSyncConditions
        runScript = snapshot.runScript
        // Only initialized drafts are ever encoded, so a decoded draft counts
        // as initialized and its one-shot init stays skipped.
        initialized = true
        restoredFromState = true
    }
}
