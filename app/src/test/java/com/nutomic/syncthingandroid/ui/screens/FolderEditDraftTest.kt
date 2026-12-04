package com.nutomic.syncthingandroid.ui.screens

import android.net.Uri
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.model.SharedWithDevice
import com.nutomic.syncthingandroid.ui.screens.folder.DeviceShareState
import com.nutomic.syncthingandroid.ui.screens.folder.FolderEditStateHolder
import com.nutomic.syncthingandroid.ui.screens.folder.decodeFolderDraft
import com.nutomic.syncthingandroid.ui.screens.folder.encodeFolderDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Process-death round trip of the folder edit draft (see FolderEditDraft.kt).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FolderEditDraftTest {

    @Test
    fun roundTrip_restoresEverythingTheUserEdited() {
        val holder = FolderEditStateHolder().apply {
            folder = Folder(id = "f1", label = "Camera", path = "/sdcard/Camera").apply {
                addDevice(SharedWithDevice().apply {
                    deviceID = "DEV1"
                    encryptionPassword = "secret"
                })
            }
            folderUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM")
            needsUpdate = true
            ignoreListNeedsUpdate = true
            ignoreListText = "(?d)Thumbs.db"
            deviceStates = listOf(
                // The password survives un-sharing + re-sharing only here: the
                // folder model re-adds the device with an empty password.
                DeviceShareState(
                    device = com.nutomic.syncthingandroid.model.Device(
                        deviceID = "DEV1", name = "Pixel", group = "home",
                    ),
                    shared = true,
                    password = "secret",
                    touched = true,
                ),
            )
            customSyncConditions = true
            runScript = true
            isSaving = true // must NOT be restored: the save coroutine died
            initialized = true
            ignoreListLoaded = true
        }

        val restored = decodeFolderDraft(encodeFolderDraft(holder)!!)

        val folder = restored.folder!!
        assertEquals("f1", folder.id)
        assertEquals("Camera", folder.label)
        assertEquals("/sdcard/Camera", folder.path)
        assertEquals("secret", folder.getDevice("DEV1")?.encryptionPassword)
        assertEquals(holder.folderUri, restored.folderUri)
        assertTrue(restored.needsUpdate)
        assertTrue(restored.ignoreListNeedsUpdate)
        assertEquals("(?d)Thumbs.db", restored.ignoreListText)
        assertTrue(restored.ignoreListLoaded)
        assertTrue(restored.customSyncConditions)
        assertTrue(restored.runScript)
        assertFalse(restored.isSaving)
        // The restored draft must verify the folder still exists before saving.
        assertTrue(restored.restoredFromState)

        val share = restored.deviceStates.single()
        assertEquals("DEV1", share.device.deviceID)
        assertEquals("Pixel", share.device.name)
        assertEquals("home", share.device.group)
        assertTrue(share.shared)
        assertEquals("secret", share.password)
        assertTrue(share.touched)
        // canWriteToPath is deliberately re-derived after restore.
        assertFalse(restored.canWriteToPath)
    }

    @Test
    fun encode_returnsNullBeforeTheDraftIsLoaded() {
        // The skeleton holder created by the store must never overwrite a
        // previously saved draft with an empty one.
        assertNull(encodeFolderDraft(FolderEditStateHolder()))
    }

    @Test
    fun encode_returnsNullWhileInitIsStillRunning() {
        // The init writes `folder` first and fills prefs/share/pending device
        // later. A snapshot in that window would freeze defaults and, after
        // restore, skip the init that fills them.
        val midInit = FolderEditStateHolder().apply {
            folder = Folder(id = "f1", label = "Camera", path = "/sdcard/Camera")
            needsUpdate = true
        }
        assertNull(encodeFolderDraft(midInit))

        midInit.initialized = true
        assertNotNull(encodeFolderDraft(midInit))
    }

    @Test
    fun restoredCreateDraft_isPersistedAndFlaggedLikeAnEditDraft() {
        // A create draft is persisted by the same codec. The screen releases
        // the restoredFromState save gate for create drafts without an
        // existence check (a POST of a new folder cannot resurrect anything),
        // so the restored draft must otherwise be complete.
        val create = FolderEditStateHolder().apply {
            folder = Folder(id = "new-folder", label = "New", path = "/sdcard/New")
            needsUpdate = true
            initialized = true
            ignoreListLoaded = true // a create draft never loads ignore rules
        }

        val restored = decodeFolderDraft(encodeFolderDraft(create)!!)

        assertEquals("new-folder", restored.folder!!.id)
        assertTrue(restored.ignoreListLoaded)
        assertTrue(restored.restoredFromState)
    }

    @Test
    fun encodeWithoutIgnoreList_markersTheDraftAsStillLoadingThem() {
        // A failed REST read leaves the ignore text empty. The draft must still
        // be persisted (otherwise the whole edit is lost), flagged as "rules
        // not loaded" so the restored editor re-fetches instead of saving the
        // empty placeholder over the configured rules.
        val holder = FolderEditStateHolder().apply {
            folder = Folder(id = "f1", label = "Camera", path = "/sdcard/Camera")
            needsUpdate = true
            initialized = true
            ignoreListLoaded = false
        }

        val restored = decodeFolderDraft(encodeFolderDraft(holder)!!)

        assertFalse(restored.ignoreListLoaded)
        assertEquals("", restored.ignoreListText)
    }
}
