package com.nutomic.syncthingandroid.ui.screens.device

import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.util.Compression
import com.nutomic.syncthingandroid.util.draftJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * Serialized form of an unsaved device-edit draft, stored in app-private
 * storage and referenced by UUID in saved instance state so process death does
 * not discard the user's input
 * (see [com.nutomic.syncthingandroid.ui.nav.EditStateStore.snapshot] and
 * EditDraftPersistence.kt).
 *
 * The folder share list is part of the draft because its toggles and
 * encryption passwords only reach the folder models on save. Each entry also
 * persists its `touched` flag, so the editor's config refresh keeps the user's
 * values instead of overwriting them with the live share state.
 */
@Serializable
internal data class DeviceEditSnapshot(
    val device: Device,
    val baselineDevice: Device? = null,
    val needsUpdate: Boolean = false,
    val customSyncConditions: Boolean = false,
    val compressionIndex: Int = Compression.METADATA.index,
    val deviceIdText: String = "",
    val folderStates: List<FolderShareSnapshot> = emptyList(),
)

/**
 * Serialized share/encryption state of one folder in the device editor.
 *
 * Only the fields the share row displays (id/label/path) are kept instead of
 * the whole 45-field Folder model: share rows need no other config data, and
 * keeping snapshots compact reduces private-file reads and writes.
 * The full live Folder is restored by the editor's first config reload; a
 * restored draft never saves these snapshot objects (see
 * DeviceEditStateHolder.folderStatesLive).
 */
@Serializable
internal data class FolderShareSnapshot(
    val folderId: String,
    val folderLabel: String = "",
    val folderPath: String = "",
    val shared: Boolean,
    val encryptionPassword: String,
    val touched: Boolean = false,
)

/** Minimal folder for display before the live config arrives. */
internal fun FolderShareSnapshot.toFolder(): Folder =
    Folder(id = folderId, label = folderLabel, path = folderPath)

/**
 * Encodes the holder for saved instance state. Returns null until the one-shot
 * init has fully completed (see [DeviceEditStateHolder.initialized]): a
 * half-initialized draft has correct-looking defaults for fields the init
 * still has to fill, and restoring it would skip that init.
 */
internal fun encodeDeviceDraft(holder: DeviceEditStateHolder): String? {
    if (!holder.initialized) return null
    val device = holder.device ?: return null
    return draftJson.encodeToString(
        DeviceEditSnapshot(
            device = device,
            baselineDevice = holder.baseDevice,
            needsUpdate = holder.needsUpdate,
            customSyncConditions = holder.customSyncConditions,
            compressionIndex = holder.compressionIndex,
            deviceIdText = holder.deviceIdText,
            folderStates = holder.folderStates.map {
                FolderShareSnapshot(
                    folderId = it.folder.id,
                    folderLabel = it.folder.label,
                    folderPath = it.folder.path,
                    shared = it.shared,
                    encryptionPassword = it.password,
                    touched = it.touched,
                )
            },
        )
    )
}

/**
 * Rebuilds a holder from saved instance state. Entries restored with
 * [FolderShareSnapshot.touched] keep the user's toggle/password through the
 * config refresh that runs after the editor reopens; untouched entries follow
 * the live config exactly as they did before the process died.
 */
internal fun decodeDeviceDraft(text: String): DeviceEditStateHolder {
    val snapshot = draftJson.decodeFromString<DeviceEditSnapshot>(text)
    return DeviceEditStateHolder().apply {
        device = snapshot.device
        baseDevice = snapshot.baselineDevice
        needsUpdate = snapshot.needsUpdate
        customSyncConditions = snapshot.customSyncConditions
        compressionIndex = snapshot.compressionIndex
        deviceIdText = snapshot.deviceIdText
        folderStates = snapshot.folderStates.map {
            FolderShareState(
                folder = it.toFolder(),
                shared = it.shared,
                password = it.encryptionPassword,
                touched = it.touched,
            )
        }
        // Only fully initialized drafts are ever encoded, so a decoded draft
        // counts as initialized and its one-shot init stays skipped.
        initialized = true
        // The share list is a pre-death snapshot until the first live reload:
        // the screen must verify the device still exists and must not save
        // back stale folder objects.
        restoredFromState = true
    }
}
