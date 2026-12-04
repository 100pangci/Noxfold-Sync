package com.nutomic.syncthingandroid.activities

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import com.nutomic.syncthingandroid.ui.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.CompositionLocalsHost
import com.nutomic.syncthingandroid.ui.nav.EditStateStore
import com.nutomic.syncthingandroid.ui.nav.ResultBus
import com.nutomic.syncthingandroid.ui.nav.clearEditDraftFile
import com.nutomic.syncthingandroid.ui.nav.newEditDraftFileId
import com.nutomic.syncthingandroid.ui.nav.putEditDrafts
import com.nutomic.syncthingandroid.ui.nav.restoreEditDrafts
import com.nutomic.syncthingandroid.ui.nav.validEditDraftFileId
import com.nutomic.syncthingandroid.ui.screens.folder.FolderEditScreen
import com.nutomic.syncthingandroid.ui.screens.folder.FolderEditStateHolder
import com.nutomic.syncthingandroid.ui.screens.folder.LocalFolderEditStateStore
import com.nutomic.syncthingandroid.ui.screens.folder.decodeFolderDraft
import com.nutomic.syncthingandroid.ui.screens.folder.encodeFolderDraft
import com.nutomic.syncthingandroid.ui.screens.folder.folderEditStateKey

/**
 * Deep link host for the "folder shared by device" notification.
 * Ported from the legacy View based FolderActivity; the UI now lives in
 * [com.nutomic.syncthingandroid.ui.screens.folder.FolderEditScreen].
 */
class FolderActivity : SyncthingActivity() {

    // Activity field (not remember {}) so onSaveInstanceState can snapshot the
    // draft and restore it after process death. Single-screen host: the store
    // holds exactly one draft.
    private val folderEditStateStore = EditStateStore { FolderEditStateHolder() }
    private var folderDraftFileId = newEditDraftFileId()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val folderId = intent.getStringExtra(EXTRA_FOLDER_ID)
        val folderLabel = intent.getStringExtra(EXTRA_FOLDER_LABEL)
        val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID)
        val isCreate = intent.getBooleanExtra(EXTRA_IS_CREATE, false)
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val receiveEncrypted = intent.getBooleanExtra(EXTRA_RECEIVE_ENCRYPTED, false)

        folderDraftFileId = validEditDraftFileId(
            savedInstanceState?.getString(STATE_FOLDER_DRAFT_FILE_ID)
        ) ?: folderDraftFileId
        savedInstanceState?.restoreEditDrafts(
            this, STATE_FOLDER_DRAFT, folderDraftFileId,
            folderEditStateStore, ::decodeFolderDraft,
        )
        // The screen reads exactly this key; drop anything else so a restored
        // draft can never shadow a different edit session.
        folderEditStateStore.retainAll(setOf(folderEditStateKey(folderId, isCreate)))

        val resultBus = ResultBus()
        setContent {
            ApplicationTheme {
                // Single-screen host: the store has exactly one draft (no back stack
                // to watch); it is persisted through onSaveInstanceState.
                CompositionLocalsHost(activity = this, resultBus = resultBus) {
                    CompositionLocalProvider(
                        LocalFolderEditStateStore provides folderEditStateStore,
                    ) {
                        FolderEditScreen(
                            folderId = folderId,
                            folderLabel = folderLabel,
                            isCreate = isCreate,
                            deviceId = deviceId,
                            receiveEncrypted = receiveEncrypted,
                            notificationId = notificationId,
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_FOLDER_DRAFT_FILE_ID, folderDraftFileId)
        outState.putEditDrafts(
            this, STATE_FOLDER_DRAFT, folderDraftFileId,
            folderEditStateStore, ::encodeFolderDraft,
        )
    }

    override fun onDestroy() {
        if (isFinishing) clearEditDraftFile(this, folderDraftFileId)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DEVICE_ID = ".activities.FolderActivity.DEVICE_ID"
        const val EXTRA_FOLDER_ID = ".activities.FolderActivity.FOLDER_ID"
        const val EXTRA_FOLDER_LABEL = ".activities.FolderActivity.FOLDER_LABEL"
        const val EXTRA_IS_CREATE = ".activities.FolderActivity.IS_CREATE"
        const val EXTRA_NOTIFICATION_ID = ".activities.FolderActivity.NOTIFICATION_ID"
        const val EXTRA_RECEIVE_ENCRYPTED = ".activities.FolderActivity.RECEIVE_ENCRYPTED"

        private const val STATE_FOLDER_DRAFT = "edit_draft.folder"
        private const val STATE_FOLDER_DRAFT_FILE_ID = "edit_draft.folder_file_id"
    }
}
