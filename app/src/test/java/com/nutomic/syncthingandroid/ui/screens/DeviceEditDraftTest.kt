package com.nutomic.syncthingandroid.ui.screens

import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.ui.screens.device.DeviceEditStateHolder
import com.nutomic.syncthingandroid.ui.screens.device.FolderShareState
import com.nutomic.syncthingandroid.ui.screens.device.decodeDeviceDraft
import com.nutomic.syncthingandroid.ui.screens.device.encodeDeviceDraft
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
 * Process-death round trip of the device edit draft (see DeviceEditDraft.kt).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceEditDraftTest {

    @Test
    fun roundTrip_restoresEverythingTheUserEdited() {
        val holder = DeviceEditStateHolder().apply {
            device = Device(deviceID = "DEV1", name = "Pixel", addresses = listOf("tcp://1.2.3.4"))
            needsUpdate = true
            customSyncConditions = true
            compressionIndex = 2
            deviceIdText = "DEV1-EDITED"
            folderStates = listOf(
                FolderShareState(
                    folder = Folder(id = "f1", label = "Camera", path = "/sdcard/Camera"),
                    shared = true,
                    password = "secret",
                    touched = true, // the user toggled this one before the process died
                ),
                FolderShareState(
                    folder = Folder(id = "f2", label = "Docs", path = "/sdcard/Docs"),
                    shared = false,
                    password = "",
                    touched = false,
                ),
            )
            initialized = true
        }

        val restored = decodeDeviceDraft(encodeDeviceDraft(holder)!!)

        val device = restored.device!!
        assertEquals("DEV1", device.deviceID)
        assertEquals("Pixel", device.name)
        assertEquals(listOf("tcp://1.2.3.4"), device.addresses)
        assertTrue(restored.needsUpdate)
        assertTrue(restored.customSyncConditions)
        assertEquals(2, restored.compressionIndex)
        assertEquals("DEV1-EDITED", restored.deviceIdText)

        assertEquals(2, restored.folderStates.size)
        val shared = restored.folderStates.single { it.folder.id == "f1" }
        assertEquals("Camera", shared.folder.label)
        assertEquals("/sdcard/Camera", shared.folder.path)
        assertTrue(shared.shared)
        assertEquals("secret", shared.password)
        // Toggled entries must survive the post-reopen config refresh; untouched
        // ones stay refreshable.
        assertTrue(shared.touched)
        val untouched = restored.folderStates.single { it.folder.id == "f2" }
        assertEquals(false, untouched.shared)
        assertEquals(false, untouched.touched)
        // The restored share list is a snapshot: the screen must verify the
        // device still exists and must not save it before the live reload.
        assertTrue(restored.restoredFromState)
        assertFalse(restored.folderStatesLive)
    }

    @Test
    fun encode_returnsNullBeforeTheDraftIsLoaded() {
        assertNull(encodeDeviceDraft(DeviceEditStateHolder()))
    }

    @Test
    fun encode_returnsNullWhileInitIsStillRunning() {
        // The init writes `device` before syncHolderFromDevice fills id text /
        // compression / prefs. A snapshot in that window would freeze defaults
        // and, after restore, skip the init entirely.
        val midInit = DeviceEditStateHolder().apply {
            device = Device(deviceID = "DEV1", name = "Pixel")
        }
        assertNull(encodeDeviceDraft(midInit))

        midInit.initialized = true
        assertNotNull(encodeDeviceDraft(midInit))
    }

    @Test
    fun touchedFlag_defaultsToFalseForLiveEntries() {
        val live = FolderShareState(Folder(id = "f1"), shared = false, password = "")
        assertFalse(live.touched)
    }
}
