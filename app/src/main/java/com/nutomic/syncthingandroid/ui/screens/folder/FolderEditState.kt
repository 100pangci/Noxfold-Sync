package com.nutomic.syncthingandroid.ui.screens.folder

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.ui.nav.EditStateStore

/**
 * Remembers the folder model, the SAF uri and the dirty flags.
 */
internal class FolderEditStateHolder {
    var folder by mutableStateOf<Folder?>(null)
    /** Original config model used to detect only fields this draft changed. */
    var baseFolder by mutableStateOf<Folder?>(null)
    var folderUri by mutableStateOf<Uri?>(null)
    var needsUpdate by mutableStateOf(false)
    var ignoreListNeedsUpdate by mutableStateOf(false)
    var isSaving by mutableStateOf(false)
    var canWriteToPath by mutableStateOf(false)

    /**
     * True once the write probe has measured [canWriteToPath], whatever the
     * result. Not persisted: the probe is re-run after a restored draft (the
     * path may have become writable/read-only while the app was dead). The
     * retry effect uses it to avoid probing twice on the normal open path,
     * while still healing an init tail that was cancelled before its probe.
     */
    var canWriteToPathKnown by mutableStateOf(false)
    var ignoreListText by mutableStateOf("")
    var deviceStates by mutableStateOf<List<DeviceShareState>>(emptyList())
    var customSyncConditions by mutableStateOf(false)
    var runScript by mutableStateOf(false)

    /**
     * Group names currently used by the configured folders, offered as
     * dropdown suggestions in the group picker. Loaded when the editor opens
     * and refreshed every time the picker is opened (see loadFolderGroupOptions).
     */
    var groupOptions by mutableStateOf<List<String>>(emptyList())

    /**
     * Bumped whenever the folder model is changed from a dialog (type, pull
     * order, versioning). Sections reading the Java model directly are keyed
     * on this so they recompose reliably.
     */
    var configVersion by mutableStateOf(0)

    /**
     * True once [initFolderEditState] has populated every cheap, synchronously
     * filled field (model, prefs, pending notification share) or a decoded
     * draft was restored. A draft must never be persisted before this: an
     * early snapshot would freeze defaults and restoring it would skip the
     * init - silently dropping the notification-triggered device share and
     * resetting the run-script / custom-sync-condition prefs to false on the
     * next save. The slow tail (ignore rules, write probe) runs afterwards
     * and is safe to capture incomplete: restore re-fetches/re-measures it.
     */
    var initialized by mutableStateOf(false)

    /**
     * True once the folder's ignore rules have been read into
     * [ignoreListText] (or immediately for a new folder, which never loads
     * them). The REST read is asynchronous and may fail; it is persisted with
     * the draft so a restored editor knows it still has to fetch the rules
     * (see FolderEditScreen) instead of treating the empty placeholder as the
     * configured list - saving that would wipe the server-side rules.
     */
    var ignoreListLoaded by mutableStateOf(false)

    /**
     * True when the draft was decoded from saved instance state (and its init
     * was skipped). Used once, when the live config first becomes available,
     * to verify the folder still exists: saving a restored draft of a folder
     * deleted while the app was dead would resurrect it.
     */
    var restoredFromState by mutableStateOf(false)
}

/**
 * Holds the unsaved draft state of [FolderEditScreen] OUTSIDE the Navigation 3
 * entry composition, keyed by [folderEditStateKey] (see [EditStateStore] for
 * the lifecycle and why plain remember/rememberSaveable are not enough).
 */
internal val LocalFolderEditStateStore =
    staticCompositionLocalOf<EditStateStore<FolderEditStateHolder>> {
        error("FolderEditStateStore not provided")
    }

/**
 * Stable identity of a folder edit session. Deliberately independent of the
 * share/notification extras: re-entering the same folder's editor (from home,
 * or via a new share notification) continues the same draft while the route is
 * still on the stack, and starts fresh once it has been evicted.
 */
internal fun folderEditStateKey(folderId: String?, isCreate: Boolean): String =
    if (isCreate || folderId == null) "create" else "edit:$folderId"

