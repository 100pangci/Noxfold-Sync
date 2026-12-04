package com.nutomic.syncthingandroid.activities

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import com.nutomic.syncthingandroid.ui.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.CompositionLocalsHost
import com.nutomic.syncthingandroid.ui.nav.EditStateStore
import com.nutomic.syncthingandroid.ui.nav.LocalAppNavigator
import com.nutomic.syncthingandroid.ui.nav.ResultBus
import com.nutomic.syncthingandroid.ui.nav.clearEditDraftFile
import com.nutomic.syncthingandroid.ui.nav.newEditDraftFileId
import com.nutomic.syncthingandroid.ui.nav.putEditDrafts
import com.nutomic.syncthingandroid.ui.nav.restoreEditDrafts
import com.nutomic.syncthingandroid.ui.nav.validEditDraftFileId
import com.nutomic.syncthingandroid.ui.screens.device.DeviceEditScreen
import com.nutomic.syncthingandroid.ui.screens.device.DeviceEditStateHolder
import com.nutomic.syncthingandroid.ui.screens.device.LocalDeviceEditStateStore
import com.nutomic.syncthingandroid.ui.screens.device.decodeDeviceDraft
import com.nutomic.syncthingandroid.ui.screens.device.deviceEditStateKey
import com.nutomic.syncthingandroid.ui.screens.device.encodeDeviceDraft

/**
 * Deep link host for the "device wants to connect" notification.
 * Ported from the legacy View based DeviceActivity; the UI now lives in
 * [com.nutomic.syncthingandroid.ui.screens.device.DeviceEditScreen].
 */
class DeviceActivity : SyncthingActivity() {

    // Activity field (not remember {}) so onSaveInstanceState can snapshot the
    // draft and restore it after process death. Single-screen host: the store
    // holds exactly one draft.
    private val deviceEditStateStore = EditStateStore { DeviceEditStateHolder() }
    private var deviceDraftFileId = newEditDraftFileId()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID)
        val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
        val isCreate = intent.getBooleanExtra(EXTRA_IS_CREATE, false)
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)

        deviceDraftFileId = validEditDraftFileId(
            savedInstanceState?.getString(STATE_DEVICE_DRAFT_FILE_ID)
        ) ?: deviceDraftFileId
        savedInstanceState?.restoreEditDrafts(
            this, STATE_DEVICE_DRAFT, deviceDraftFileId,
            deviceEditStateStore, ::decodeDeviceDraft,
        )
        // The screen reads exactly this key; drop anything else so a restored
        // draft can never shadow a different edit session.
        deviceEditStateStore.retainAll(setOf(deviceEditStateKey(deviceId, isCreate)))

        val resultBus = ResultBus()
        setContent {
            ApplicationTheme {
                // Single-screen host: the store has exactly one draft (no back stack
                // to watch); it is persisted through onSaveInstanceState.
                CompositionLocalsHost(activity = this, resultBus = resultBus) {
                    CompositionLocalProvider(
                        LocalDeviceEditStateStore provides deviceEditStateStore,
                    ) {
                        DeviceEditScreen(
                            deviceId = deviceId,
                            deviceName = deviceName,
                            isCreate = isCreate,
                            notificationId = notificationId,
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_DEVICE_DRAFT_FILE_ID, deviceDraftFileId)
        outState.putEditDrafts(
            this, STATE_DEVICE_DRAFT, deviceDraftFileId,
            deviceEditStateStore, ::encodeDeviceDraft,
        )
    }

    override fun onDestroy() {
        if (isFinishing) clearEditDraftFile(this, deviceDraftFileId)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NOTIFICATION_ID = ".activities.DeviceActivity.NOTIFICATION_ID"
        const val EXTRA_DEVICE_ID = ".activities.DeviceActivity.DEVICE_ID"
        const val EXTRA_DEVICE_NAME = ".activities.DeviceActivity.DEVICE_NAME"
        const val EXTRA_IS_CREATE = ".activities.DeviceActivity.IS_CREATE"

        private const val STATE_DEVICE_DRAFT = "edit_draft.device"
        private const val STATE_DEVICE_DRAFT_FILE_ID = "edit_draft.device_file_id"
    }
}
