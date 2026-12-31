package com.nutomic.syncthingandroid.ui.screens.device

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.activities.AdaptiveCaptureActivity
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.DiscoveredDevice
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RestApi
import com.nutomic.syncthingandroid.ui.LocalServiceState
import com.nutomic.syncthingandroid.ui.LocalSyncthingService
import com.nutomic.syncthingandroid.ui.adaptive.AdaptiveContent
import com.nutomic.syncthingandroid.ui.adaptive.adaptiveContentSideInset
import com.nutomic.syncthingandroid.ui.appPreferences
import com.nutomic.syncthingandroid.ui.dialogs.CompressionDialog
import com.nutomic.syncthingandroid.ui.dialogs.ConfirmDialog
import com.nutomic.syncthingandroid.ui.dialogs.DeviceIdQrDialog
import com.nutomic.syncthingandroid.ui.nav.AppRoute
import com.nutomic.syncthingandroid.ui.nav.EditStateStore
import com.nutomic.syncthingandroid.ui.nav.LocalAppNavigator
import com.nutomic.syncthingandroid.ui.nav.mergeEditedModel
import com.nutomic.syncthingandroid.util.Compression
import com.nutomic.syncthingandroid.util.ConfigRouter
import com.nutomic.syncthingandroid.util.ConfigXml
import com.nutomic.syncthingandroid.util.deepCopy
import com.nutomic.syncthingandroid.util.isTelevision

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class FolderShareState(
    val folder: Folder,
    val shared: Boolean,
    val password: String,
    /**
     * True once the user changed this entry, or after it was restored from
     * saved instance state. The config refresh keeps touched entries as-is;
     * untouched ones follow the live config.
     */
    val touched: Boolean = false,
)

/**
 * Per-field compose state for the device edit screen. Fields are kept
 * individually (instead of one data class holding the mutable Java model) so
 * that every change reliably triggers recomposition. The draft device model
 * lives here too (NOT in rememberSaveable): the whole holder is store-backed
 * so the draft survives being covered by another route, and is evicted when
 * the route leaves the back stack - avoiding the stale-draft resurrection a
 * SaveableStateHolder-backed value would risk.
 */
internal class DeviceEditStateHolder {
    var device by mutableStateOf<Device?>(null)
    /** Original config model used to detect only fields this draft changed. */
    var baseDevice by mutableStateOf<Device?>(null)
    var needsUpdate by mutableStateOf(false)
    var isSaving by mutableStateOf(false)
    var folderStates by mutableStateOf<List<FolderShareState>>(emptyList())
    var customSyncConditions by mutableStateOf(false)
    var compressionIndex by mutableStateOf(Compression.METADATA.index)
    var deviceIdText by mutableStateOf("")

    /**
     * Group names currently used by the configured devices, offered as
     * dropdown suggestions in the group picker. Loaded when the editor opens
     * and refreshed every time the picker is opened (see loadDeviceGroupOptions).
     */
    var groupOptions by mutableStateOf<List<String>>(emptyList())

    /**
     * True once the one-shot init has fully populated this draft (model loaded,
     * prefs read) or a decoded draft was restored. A draft must never be
     * persisted before this: restoring a half-initialized draft would skip the
     * init and freeze its default fields. See encodeDeviceDraft.
     */
    var initialized by mutableStateOf(false)

    /**
     * False while [folderStates] is still a saved snapshot rather than the
     * live config. Saving PUTs every entry's whole folder, so saving before the
     * 450 ms rebase would silently drop shares added while the app was dead.
     * Untouched drafts are always live (the list is rebuilt when it loads).
     */
    var folderStatesLive by mutableStateOf(false)

    /**
     * True when the draft was decoded from saved instance state (and its init
     * was skipped). Used once, when the live config first becomes available,
     * to verify the device still exists: saving a restored draft of a device
     * deleted while the app was dead would resurrect it.
     */
    var restoredFromState by mutableStateOf(false)
}

/**
 * Store providing [DeviceEditStateHolder] outside the Navigation 3 entry
 * composition, keyed by [deviceEditStateKey].
 */
internal val LocalDeviceEditStateStore =
    staticCompositionLocalOf<EditStateStore<DeviceEditStateHolder>> {
        error("DeviceEditStateStore not provided")
    }

/**
 * Stable identity of a device edit session; independent of the
 * notification/scan extras (same lifecycle contract as folderEditStateKey).
 */
internal fun deviceEditStateKey(deviceId: String?, isCreate: Boolean): String =
    if (isCreate || deviceId == null) "create" else "edit:$deviceId"

/**
 * Device add/edit screen, ported from the legacy DeviceActivity.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceEditScreen(
    deviceId: String?,
    deviceName: String?,
    isCreate: Boolean,
    notificationId: Int,
) {
    val context = LocalContext.current
    val navigator = LocalAppNavigator.current
    val service = LocalSyncthingService.current
    val serviceState = LocalServiceState.current
    val api = service?.api
    val apiConfigLoaded = api?.isConfigLoaded ?: false
    val configRouter = remember { ConfigRouter(context) }
    val preferences = context.appPreferences()
    val prefExpertMode = preferences.getBoolean(Constants.PREF_EXPERT_MODE, false)
    val scope = rememberCoroutineScope()

    // Draft state is store-backed (NOT remember/rememberSaveable): Nav3 disposes this
    // entry while the sync conditions route is on top, and the draft has to survive
    // that while staying evictable when the edit session ends. See EditStateStore.
    val holder = LocalDeviceEditStateStore.current.stateFor(deviceEditStateKey(deviceId, isCreate))
    var device by holder::device

    // Init the model once. Holder-keyed: see FolderEditScreen's init effect comment
    // on Nav3 composition reuse across a fast pop -> re-push of the same route.
    LaunchedEffect(holder) {
        if (device != null) return@LaunchedEffect
        val d = if (isCreate) {
            Device().apply {
                name = deviceName ?: ""
                deviceID = deviceId ?: ""
                addresses = listOf("dynamic")
                compression = Compression.METADATA.getValue(context)
            }
        } else {
            var found: Device? = null
            // config.xml DOM parse (api is deliberately null here): keep it off the
            // main thread so the enter transition stays smooth.
            for (current in withContext(Dispatchers.IO) { configRouter.getDevices(null, false) }) {
                if (current.deviceID == (deviceId ?: "")) {
                    found = current
                    break
                }
            }
            if (found == null) {
                // Device not found, maybe it was deleted.
                navigator.navigateBack()
                return@LaunchedEffect
            }
            found.paused = configRouter.userPause(Constants.PREF_OBJECT_PREFIX_DEVICE + found.deviceID, found.paused)
            found
        }
        device = d
        syncHolderFromDevice(holder, d, context, isCreate, preferences)
        holder.baseDevice = if (isCreate) null else deepCopy(d)
        // Everything the saved-instance-state draft needs is populated now; the
        // folder share list rebuilds from the live config below and is not part
        // of the init contract.
        holder.initialized = true
    }
    // Group name suggestions are loaded outside the one-shot draft init: the
    // init used to fill them only at its tail, so an interrupted init / reused
    // draft left the picker with no options at all (only "ungrouped" + the
    // current group). Rebases on the REST config once the service is up;
    // opening the picker refreshes them again.
    LaunchedEffect(holder, apiConfigLoaded) {
        holder.groupOptions = loadDeviceGroupOptions(configRouter, api)
    }
    // Refresh action handed to the group picker: called on every expand so the
    // list reflects moves made while the draft was alive (or heals an empty
    // list left behind by an interrupted init).
    val refreshGroupOptions: () -> Unit = {
        scope.launch { holder.groupOptions = loadDeviceGroupOptions(configRouter, api) }
    }

    var discoveredDevices by remember { mutableStateOf<Map<String, DiscoveredDevice>?>(null) }
    // Folder list is a full-config Gson deep copy (or a config.xml DOM parse when the
    // api is down): load it off the main thread instead of blocking composition.
    var folders by remember(apiConfigLoaded) { mutableStateOf<List<Folder>?>(null) }
    LaunchedEffect(apiConfigLoaded) {
        folders = withContext(Dispatchers.IO) { configRouter.getFolders(api) }
    }
    // A restored draft skipped the init, including its "device not found" check:
    // the device may have been deleted while the app was dead. Saving it would
    // POST the whole stale object and resurrect it. Same contract as the init -
    // including the config.xml fallback when the service is down.
    LaunchedEffect(apiConfigLoaded, holder.device?.deviceID) {
        if (!holder.restoredFromState) return@LaunchedEffect
        val d = device ?: return@LaunchedEffect
        if (isCreate || d.deviceID.isEmpty()) {
            // Nothing to verify: the draft creates a device, it cannot
            // resurrect one.
            holder.restoredFromState = false
            return@LaunchedEffect
        }
        delay(450)
        val devices = try {
            withContext(Dispatchers.IO) { configRouter.getDevices(api, false) }
        } catch (e: ConfigXml.OpenConfigException) {
            null // Cannot verify: keep editing, same as before.
        }
        // Cleared only after the check: save() gates on the flag, so a save
        // racing it is refused, and a cancelled check (Nav3 composition reuse)
        // leaves the flag set for the next composition to retry.
        if (devices != null && devices.none { it.deviceID == d.deviceID }) {
            navigator.navigateBack()
            return@LaunchedEffect
        }
        holder.restoredFromState = false
    }

    // Refresh folder share states whenever the folders list or device id changes.
    // The delay keeps the state-write recomposition out of the enter transition.
    // Entries the user toggled (or that were restored after process death) are
    // kept, rebased onto the live folder object: saving PUTs the whole folder, so
    // a stale snapshot would clobber newer share state in the rest of the config.
    LaunchedEffect(folders, device?.deviceID) {
        delay(450)
        val currentFolders = folders ?: return@LaunchedEffect
        val d = device ?: return@LaunchedEffect
        val previous = holder.folderStates.associateBy { it.folder.id }
        holder.folderStates = currentFolders.map { folder ->
            val restored = previous[folder.id]
            if (restored != null && restored.touched) {
                restored.copy(folder = folder)
            } else {
                val shared = folder.getDevice(d.deviceID) != null
                val password = folder.getDevice(d.deviceID)?.encryptionPassword ?: ""
                FolderShareState(folder, shared, password)
            }
        }
        holder.folderStatesLive = true
    }

    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }
    var showDiscardDialog by rememberSaveable { mutableStateOf(false) }
    var showQrDialog by rememberSaveable { mutableStateOf(false) }
    var showCompressionDialog by rememberSaveable { mutableStateOf(false) }
    var discoveryRefresh by rememberSaveable { mutableStateOf(0) }

    val qrScanLauncher = rememberLauncherForActivityResult(
        com.journeyapps.barcodescanner.ScanContract()
    ) { result ->
        val scanned = result.contents
        if (!scanned.isNullOrEmpty()) {
            device?.let { it.deviceID = scanned }
            holder.deviceIdText = scanned
            holder.needsUpdate = true
        }
    }

    // Cancel the consent notification once the service is connected. On a
    // cold start from the notification tap the service is not yet bound while
    // the init effect runs, so cancellation has to react to the service
    // becoming available instead.
    LaunchedEffect(service) {
        service?.notificationHandler?.cancelConsentNotification(notificationId)
    }

    // Query discovered devices in create mode (when the id field is still empty).
    LaunchedEffect(isCreate, apiConfigLoaded, holder.deviceIdText.isEmpty(), discoveryRefresh) {
        if (isCreate && apiConfigLoaded && holder.deviceIdText.isEmpty()) {
            api?.getDiscoveredDevices { result ->
                discoveredDevices = result
            }
        }
    }

    // Intercept back only while the draft is dirty: a clean draft lets the event reach
    // NavDisplay so the predictive pop transition (peek of the previous screen) plays,
    // a dirty draft shows the discard dialog instead (no peek, standard UX).
    BackHandler(enabled = holder.needsUpdate && !holder.isSaving) {
        showDiscardDialog = true
    }

    fun save() {
        val d = device ?: return
        if (d.deviceID.isNullOrEmpty()) {
            Toast.makeText(context, R.string.device_id_required, Toast.LENGTH_LONG).show()
            return
        }
        if (!d.checkDeviceID()) {
            Toast.makeText(context, R.string.device_id_invalid, Toast.LENGTH_LONG).show()
            return
        }
        if (!d.checkDeviceAddresses()) {
            Toast.makeText(context, R.string.device_addresses_invalid, Toast.LENGTH_LONG).show()
            return
        }
        if (!holder.folderStatesLive && holder.folderStates.isNotEmpty()) {
            // Only reachable for a draft restored from saved instance state:
            // its share list is a pre-death snapshot until the first live
            // reload lands, and saving PUTs every whole folder - the stale
            // entries would silently drop shares added while the app was dead.
            // An empty list writes nothing, so it stays allowed (old behavior).
            Toast.makeText(context, R.string.state_loading, Toast.LENGTH_SHORT).show()
            return
        }
        if (holder.restoredFromState) {
            // The restored draft skipped the init's "device not found" check
            // and its verification has not landed yet: saving could resurrect
            // a device deleted while the app was dead (updateDevice PUTs the
            // whole object). The verification clears the flag within the first
            // second of the editor being open.
            Toast.makeText(context, R.string.state_loading, Toast.LENGTH_SHORT).show()
            return
        }
        if (!isCreate && !holder.needsUpdate && holder.folderStates.none { it.touched }) {
            navigator.navigateBack()
            return
        }
        if (holder.isSaving) return
        holder.isSaving = true
        scope.launch {
            try {
                val editedDevice = deepCopy(d)
                val baseline = holder.baseDevice?.let { deepCopy(it) }
                val editedFolderStates = holder.folderStates.toList()
                val customSyncConditions = holder.customSyncConditions
                val latest = withContext(Dispatchers.IO) {
                    val latestDevice = if (isCreate) {
                        null
                    } else {
                        val originalId = baseline?.deviceID
                            ?: throw IllegalStateException("Missing device baseline")
                        configRouter.getDevices(api, false)
                            .firstOrNull { it.deviceID == originalId }
                    }
                    val latestFolders = if (editedFolderStates.any { it.touched }) {
                        configRouter.getFolders(api)
                    } else {
                        emptyList()
                    }
                    latestDevice to latestFolders
                }
                val latestDevice = latest.first
                val latestFolders = latest.second
                if (!isCreate && latestDevice == null) {
                    throw IllegalStateException("Current device config is unavailable")
                }
                if (!isCreate && baseline == null) {
                    throw IllegalStateException("Missing device baseline")
                }

                val mergedDevice = if (isCreate) {
                    editedDevice
                } else {
                    mergeEditedModel(
                        baseline = baseline!!,
                        edited = editedDevice,
                        latest = latestDevice!!,
                    )
                }
                val folderUpdates = editedFolderStates.asSequence()
                    .filter { it.touched }
                    .mapNotNull { state ->
                        val currentFolder = latestFolders.firstOrNull {
                            it.id == state.folder.id
                        } ?: return@mapNotNull null
                        val folder = deepCopy(currentFolder)
                        if (state.shared) {
                            folder.addDevice(mergedDevice)
                            folder.getDevice(mergedDevice.deviceID)?.let {
                                it.encryptionPassword = state.password
                            }
                        } else {
                            folder.removeDevice(mergedDevice.deviceID)
                        }
                        folder
                    }
                    .toList()

                // All required live models are loaded before the first write.
                // A failed/missing read above leaves the editor and draft intact.
                folderUpdates.forEach { configRouter.editFolderAndWait(api, it, pause = null) }
                if (isCreate || holder.needsUpdate) {
                    configRouter.editDeviceAndWait(api, mergedDevice,
                        editedDevice.paused.takeIf { isCreate || it != baseline?.paused })
                    if (!isCreate) {
                        preferences.edit().putBoolean(
                            Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                                Constants.PREF_OBJECT_PREFIX_DEVICE + mergedDevice.deviceID
                            ),
                            customSyncConditions
                        ).apply()
                    }
                }
                holder.isSaving = false
                navigator.navigateBack()
            } catch (e: kotlinx.coroutines.CancellationException) {
                holder.isSaving = false
                throw e
            } catch (e: Exception) {
                holder.isSaving = false
                Toast.makeText(context, R.string.state_loading, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val scanPrompt = stringResource(R.string.scan_qr_code_description)

    Surface(color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val contentSideInset = adaptiveContentSideInset(
                availableWidth = maxWidth,
                isTelevision = LocalConfiguration.current.isTelevision,
            )
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Text(stringResource(if (isCreate) R.string.add_device else R.string.edit_device))
                        },
                        navigationIcon = {
                            IconButton(onClick = {
                                if (holder.needsUpdate) showDiscardDialog = true
                                else navigator.navigateBack()
                            }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(android.R.string.cancel))
                            }
                        },
                        actions = {
                            if (!isCreate) {
                                IconButton(onClick = { showDeleteDialog = true }) {
                                    Icon(Icons.Outlined.Delete, stringResource(R.string.delete_device))
                                }
                            }
                        }
                    )
                },
                floatingActionButton = {
                    if (device != null) {
                        FloatingActionButton(
                            onClick = { save() },
                            modifier = Modifier
                                .imePadding()
                                .padding(end = contentSideInset),
                        ) {
                            Icon(
                                Icons.Outlined.Save,
                                stringResource(if (isCreate) R.string.create else R.string.save_title)
                            )
                        }
                    }
                }
            ) { innerPadding ->
                AdaptiveContent {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            // Keep the viewport above the IME (see FolderEditScreen comment):
                            // prevents system window pan + FAB imePadding double-counting.
                            .imePadding()
                    ) {
                        val d = device
                        if (d != null) {
                            DeviceEditContent(
                                device = d,
                                holder = holder,
                                isCreate = isCreate,
                                prefExpertMode = prefExpertMode,
                                discoveredDevices = discoveredDevices,
                                onDeviceMutate = { mutate ->
                                    mutate(d)
                                    holder.needsUpdate = true
                                },
                                onCompressionClick = { showCompressionDialog = true },
                                onScanQr = {
                                    qrScanLauncher.launch(
                                        com.journeyapps.barcodescanner.ScanOptions()
                                            .setCaptureActivity(AdaptiveCaptureActivity::class.java)
                                            .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                                            .setPrompt(scanPrompt)
                                            .setBeepEnabled(false)
                                            // AdaptiveCaptureActivity owns the size-aware policy.
                                            .setOrientationLocked(false)
                                    )
                                },
                                onShowQr = { showQrDialog = true },
                                onOpenSyncConditions = {
                                    navigator.navigateTo(
                                        AppRoute.SyncConditions(
                                            objectPrefixAndId = Constants.PREF_OBJECT_PREFIX_DEVICE + d.deviceID,
                                            objectReadableName = d.displayName
                                        )
                                    )
                                },
                                onOpenFolderEdit = { navigator.openFolderEdit(null, true) },
                                onRefreshDiscovery = { discoveryRefresh++ },
                                onRefreshGroupOptions = refreshGroupOptions,
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.syncthing_starting),
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showQrDialog) {
        val d = device
        if (d != null) {
            DeviceIdQrDialog(
                deviceName = d.displayName.trim(),
                deviceId = d.deviceID,
                isCurrentDevice = false,
                onDismiss = { showQrDialog = false }
            )
        } else {
            showQrDialog = false
        }
    }

    if (showDeleteDialog) {
        ConfirmDialog(
            message = stringResource(R.string.remove_device_confirm),
            onConfirm = {
                showDeleteDialog = false
                scope.launch {
                    try {
                        configRouter.removeDeviceAndWait(api, device?.deviceID ?: return@launch)
                        navigator.navigateBack()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Toast.makeText(context, R.string.state_loading, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = { showDeleteDialog = false }
        )
    }

    if (showDiscardDialog) {
        ConfirmDialog(
            message = stringResource(R.string.dialog_discard_changes),
            onConfirm = {
                showDiscardDialog = false
                navigator.navigateBack()
            },
            onDismiss = { showDiscardDialog = false }
        )
    }

    if (showCompressionDialog) {
        CompressionDialog(
            selectedIndex = holder.compressionIndex,
            onSelect = { index ->
                val compression = Compression.fromIndex(index)
                showCompressionDialog = false
                if (compression.index != holder.compressionIndex) {
                    device?.let { it.compression = compression.getValue(context) }
                    holder.compressionIndex = index
                    holder.needsUpdate = true
                }
            },
            onDismiss = { showCompressionDialog = false }
        )
    }
}

private fun syncHolderFromDevice(
    holder: DeviceEditStateHolder,
    device: Device,
    context: android.content.Context,
    isCreate: Boolean,
    preferences: android.content.SharedPreferences,
) {
    holder.deviceIdText = device.deviceID ?: ""
    holder.compressionIndex = Compression.fromValue(context, device.compression).index
    holder.needsUpdate = isCreate
    holder.customSyncConditions = if (isCreate) false else preferences.getBoolean(
        Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
            Constants.PREF_OBJECT_PREFIX_DEVICE + device.deviceID
        ), false
    )
}

/**
 * Distinct, sorted group names in use by the given devices: the suggestions
 * offered by the device group picker.
 */
private fun deviceGroupSuggestions(devices: List<Device>): List<String> =
    devices
        .mapNotNull { it.group?.trim()?.takeIf { group -> group.isNotEmpty() } }
        .distinct()
        .sorted()

/**
 * Loads the device group picker suggestions off the main thread. Runs when the
 * editor opens (independently of the draft init) and again whenever the picker
 * is opened, so an interrupted init or a stale draft can never leave the picker
 * without options.
 */
internal suspend fun loadDeviceGroupOptions(
    configRouter: ConfigRouter,
    api: RestApi?,
): List<String> = withContext(Dispatchers.IO) {
    try {
        deviceGroupSuggestions(configRouter.getDevices(api, false))
    } catch (e: ConfigXml.OpenConfigException) {
        emptyList()
    }
}
