package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import com.nutomic.syncthingandroid.util.OnResultListener1
import com.nutomic.syncthingandroid.util.PreferenceManager
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.activities.ShareActivity
import com.nutomic.syncthingandroid.http.ApiClient
import com.nutomic.syncthingandroid.model.CachedFolderStatus
import com.nutomic.syncthingandroid.model.CompletionInfo
import com.nutomic.syncthingandroid.model.Config
import com.nutomic.syncthingandroid.model.Connection
import com.nutomic.syncthingandroid.model.Connections
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.DeviceStat
import com.nutomic.syncthingandroid.model.DiscoveredDevice
import com.nutomic.syncthingandroid.model.Event
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.model.FolderIgnoreList
import com.nutomic.syncthingandroid.model.FolderStatus
import com.nutomic.syncthingandroid.model.Gui
import com.nutomic.syncthingandroid.model.IgnoredFolder
import com.nutomic.syncthingandroid.model.LocalCompletion
import com.nutomic.syncthingandroid.model.Options
import com.nutomic.syncthingandroid.model.PendingDevice
import com.nutomic.syncthingandroid.model.PendingFolder
import com.nutomic.syncthingandroid.model.RemoteCompletion
import com.nutomic.syncthingandroid.model.RemoteCompletionInfo
import com.nutomic.syncthingandroid.model.RemoteIgnoredDevice
import com.nutomic.syncthingandroid.model.SharedWithDevice
import com.nutomic.syncthingandroid.model.SystemStatus
import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.Util
import com.nutomic.syncthingandroid.util.Util.getLocalZonedDateTime
import com.nutomic.syncthingandroid.util.deepCopy
import com.nutomic.syncthingandroid.util.json as jsonCodec
import com.nutomic.syncthingandroid.util.prettyJson
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.HashSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Provides functions to interact with the syncthing REST API.
 *
 * Ported from Java in phase6b; the public API surface is unchanged. Requests still go
 * through [ApiClientBridge] (callback style) so existing callers keep working; the suspend
 * layer and cached StateFlows are added on top of this class.
 */

class RestApi(
    context: Context,
    url: URL,
    val apiKey: String,
    apiListener: OnApiAvailableListener,
    configListener: OnConfigChangedListener,
    scope: CoroutineScope? = null,
    private val runAsRoot: Boolean = false,
    private val onConfirmedLocalDiscoveryChanged: (Boolean) -> Unit = {},
) {

    companion object {
        private const val TAG = "RestApi"
        private const val SCAN_TIMEOUT_MS = 120_000L
        private const val SHUTDOWN_TIMEOUT_MS = 2_000L

        /**
         * The versioning cleanup workaround is triggered every Nth app start to save resources.
         */
        private const val VERSIONING_CLEANUP_STARTUP_INTERVAL = 10
        private const val VERSIONING_CLEANUP_INTERVAL_S_TEMPORARY = 2
        private const val VERSIONING_CLEANUP_INTERVAL_S_DEFAULT = 3600
        private const val VERSIONING_CLEANUP_RESET_DELAY_MS = 10000L

        /**
         * Process name of the "find" utility that Syncthing's versioning cleanup relies on.
         * Leftover instances are killed before re-triggering the cleanup.
         */
        private const val VERSIONING_CLEANUP_PROCESS_NAME = "find"

        /**
         * Intents we sent to to other apps that subscribed to us.
         */
        private const val ACTION_NOTIFY_FOLDER_SYNC_COMPLETE = ".ACTION_NOTIFY_FOLDER_SYNC_COMPLETE"

        /**
         * Permission for apps receiving our broadcast intents.
         */
        private const val PERMISSION_RECEIVE_SYNC_STATUS = ".permission.RECEIVE_SYNC_STATUS"
    }

    fun interface OnApiAvailableListener {
        fun onApiAvailable()
    }

    fun interface OnConfigChangedListener {
        fun onConfigChanged()
    }

    interface OnReceiveEventListener {
        fun onError()

        /**
         * Called for each event.
         */
        fun onEvent(event: Event, json: JsonElement)

        /**
         * Called after all available events have been processed.
         * @param lastId The id of the last event processed. Should be used as a starting point for
         * the next round of event processing.
         */
        fun onDone(lastId: Long)
    }

    private val context: Context = context
    @Volatile private var url: URL = url

    /**
     * Scope for fire-and-forget requests and the legacy callback API. Callbacks are
     * delivered on the main thread like Volley did (phase6a); tests may inject a scope
     * for deterministic delivery.
     */
    private val ownerScope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val restScope = CoroutineScope(
        ownerScope.coroutineContext + SupervisorJob(ownerScope.coroutineContext[Job])
    )

    private val httpsCertFile: File = Constants.getHttpsCertFile(context)

    /**
     * One [ApiClient] per GUI address (each owns an OkHttpClient connection pool).
     * The address can change at runtime (settings edit), which simply allocates
     * a new cache entry.
     */
    private val clients = ConcurrentHashMap<String, ApiClient>()

    /**
     * Overall sync completion, cached as a StateFlow (phase6b). Event-driven: updated
     * by [onTotalSyncCompletionChange] whenever the folder/device completion caches
     * change in a way that alters the aggregate. -1 means "not applicable / unknown".
     */
    private val mutableTotalSyncCompletion = MutableStateFlow(-1)
    val totalSyncCompletion: StateFlow<Int> = mutableTotalSyncCompletion.asStateFlow()

    /**
     * Results cached from systemInfo.
     */
    @Volatile private var localDeviceId: String? = null
    @Volatile private var coreStartedAt: String? = null
    private var urVersionMax: Int? = null

    /**
     * Stores the result of the last successful request to [ApiClient.URI_CONNECTIONS],
     * or null.
     */
    private var previousConnections: Connections? = null

    /**
     * Stores the timestamp of the last result of the REST API endpoint [ApiClient.URI_CONNECTIONS].
     */
    private var previousConnectionTime: Long = 0

    /**
     * In the last-finishing [readConfigFromRestApi] callback, we have to call
     * [SyncthingService.onApiAvailable] to indicate that the RestApi class is fully initialized.
     * We do this to avoid getting stuck with our main thread due to synchronous REST queries.
     * The correct indication of full initialisation is crucial to stability as other listeners of
     * SettingsActivity#SettingsFragment#onServiceStateChange need cached config and system
     * information available, e.g. SettingsFragment needs "localDeviceId".
     */
    private var asyncQueryConfigComplete = false
    private var asyncQueryVersionComplete = false
    private var asyncQuerySystemStatusComplete = false

    /**
     * Object that must be locked upon accessing the following variables:
     * asyncQueryConfigComplete, asyncQueryVersionComplete, asyncQuerySystemStatusComplete
     */
    private val asyncQueryCompleteLock = Any()

    /**
     * Object that must be locked upon accessing [config]
     */
    private val configLock = Any()

    private val enableVerboseLog: Boolean = AppPrefs.getPrefVerboseLog(context)

    /**
     * Stores the latest result of device and folder completion events.
     */
    private val localCompletion = LocalCompletion(enableVerboseLog)
    private val remoteCompletion = RemoteCompletion(enableVerboseLog)
    private var lastOnlineDeviceCount = 0
    private var lastTotalSyncCompletion = -1

    @Volatile private var hasShutdown = false
    @Volatile private var shutdownRequest: Job? = null

    private val executorService: ExecutorService = Executors.newSingleThreadExecutor()

    lateinit var notificationHandler: NotificationHandler

    private val onApiAvailableListener: OnApiAvailableListener = apiListener
    private val onConfigChangedListener: OnConfigChangedListener = configListener

    /**
     * Returns the version name, or null before the first successful version query.
     */
    var version: String? = null
        private set

    private var config: Config? = null

    @Volatile private var probe: SmartProbe? = null
    @Volatile internal var onSmartIndexed: ((String, kotlinx.serialization.json.JsonArray, Long?) -> Unit)? = null
    @Volatile var onSmartActivity: ((String?) -> Unit)? = null
    var smartMonitoring: Boolean
        get() = probe != null
        set(enabled) {
            if (enabled == smartMonitoring || hasShutdown) return
            probe = if (enabled) SmartProbe() else null
            refreshSmartScope()
        }

    val smartRevision: Long get() = probe?.revision ?: -1L
    val smartProgress: Long get() = probe?.progress ?: 0L

    private fun refreshSmartScope() {
        val session = probe ?: return
        session.configure(synchronized(configLock) { SmartTarget.from(config, localDeviceId) })
    }

    internal fun recordSmartEvent(event: Event) {
        if (probe?.event(event) == true) onSmartActivity?.invoke(event.type)
    }

    private fun smartClient(scan: Boolean): ApiClient {
        val target = url
        val timeout = if (scan) SCAN_TIMEOUT_MS else 5_000L
        return clients.getOrPut("smart/$timeout/$target") {
            // Retrying a timed-out db/scan can enqueue another copy of the same work.
            // Avoid logging URL parameters (ids and relative paths).
            ApiClient(httpsCertFile, target, apiKey, maxAttempts = 1, timeoutMs = timeout, logFailures = false)
        }
    }

    suspend fun smartProbe(): SmartEvidence = withContext(Dispatchers.IO) {
        val session = probe ?: return@withContext SmartEvidence(SmartEvidence.State.FAILED)
        val client = smartClient(scan = false)
        val evidence = session.read(coreStartedAt, client::get)
        if (!hasShutdown && probe === session) evidence else SmartEvidence(SmartEvidence.State.FAILED)
    }

    /** A successful POST acknowledges a scan only. It says nothing about peer completion. */
    suspend fun smartScan(folderId: String, sub: String? = null): Boolean {
        val session = probe ?: return false
        if (folderId.isBlank() || findFolderReadonly(folderId)?.paused != false) return false
        if (sub != null && (sub.isBlank() || sub.startsWith('/') ||
                sub.split('/').any { it == ".." || it == "." || it.isEmpty() })) return false
        val params = mutableMapOf("folder" to folderId)
        if (sub != null) params["sub"] = sub
        val ticket = session.scanStarted()
        var ok = false
        try {
            ok = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    if (hasShutdown || probe !== session) return@withContext false
                    smartClient(scan = true).post(ApiClient.URI_DB_SCAN, params)
                    !hasShutdown && probe === session
                }
            } == true
            return ok
        } catch (_: IOException) {
            return false
        } finally {
            session.scanFinished(folderId, ok, sub, ticket)
            if (probe === session) onSmartActivity?.invoke(null)
        }
    }

    /** Called by the scheduler after the final generation, policy and SAF checks. */
    suspend fun confirmSmartCompletion(evidence: SmartEvidence, current: () -> Boolean = { true }) {
        val bridge = (context.applicationContext as SyncthingApp).safBridge
        // The preceding script may have changed another folder or the session.
        // Consume only the action about to be handed off. Keep the rest for revalidation.
        for (id in evidence.completeFolders) {
            if (!current() || hasShutdown || smartRevision != evidence.revision) return
            val folder = findFolderReadonly(id) ?: continue
            if (folder.paused || !bridge.writebackConfirmed(folder.path)) continue
            val device = probe?.takeCompletions(evidence, setOf(id))?.get(id) ?: continue
            if (folder.getDevice(device) == null) continue
            localCompletion.setRemoteIndexUpdated(id, false)
            // A successful handoff must finish before shutdown cancels the API scope.
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                onFolderSyncCompleted(folder, "idle", device)
            }
        }
    }

    init {
        val app = context.applicationContext as SyncthingApp
        notificationHandler = app.notificationHandler
    }

    private fun clientFor(targetUrl: URL): ApiClient =
        clients.getOrPut(targetUrl.toString()) { ApiClient(httpsCertFile, targetUrl, apiKey) }

    /**
     * Fire-and-forget GET with optional success/error callbacks, mirroring the deleted
     * ApiClientBridge: returns immediately, exactly one of the callbacks runs later on
     * [restScope] (main thread in production). A null [onError] means "log and swallow"
     * (ApiClient already logs each failure).
     */
    private fun apiGet(
        path: String,
        params: Map<String, String>? = null,
        onSuccess: ((String) -> Unit)? = null,
        onError: ((IOException) -> Unit)? = null,
    ) {
        val targetUrl = url
        restScope.launch {
            try {
                // NOTE: request first, invoke after - `onSuccess?.invoke(post(...))` would
                // skip the request entirely when the callback is null (safe-call evaluation).
                val result = clientFor(targetUrl).get(path, params ?: emptyMap())
                onSuccess?.invoke(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                onError?.invoke(e)
            }
        }
    }

    /** Fire-and-forget POST, see [apiGet]. */
    private fun apiPost(
        path: String,
        params: Map<String, String>? = null,
        body: String? = null,
        onSuccess: ((String) -> Unit)? = null,
    ) {
        val targetUrl = url
        restScope.launch {
            try {
                // NOTE: request first, invoke after - `onSuccess?.invoke(post(...))` would
                // skip the request entirely when the callback is null (safe-call evaluation).
                val result = clientFor(targetUrl).post(path, params ?: emptyMap(), body)
                onSuccess?.invoke(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // Swallowed like the old bridge's default error handler; ApiClient logged it.
            }
        }
    }

    /**
     * Gets local device ID, syncthing version and config, then calls all OnApiAvailableListeners.
     */
    fun readConfigFromRestApi() {
        LogV("Querying config from REST ...")
        synchronized(asyncQueryCompleteLock) {
            asyncQueryVersionComplete = false
            asyncQueryConfigComplete = false
            asyncQuerySystemStatusComplete = false
        }
        apiGet(ApiClient.URI_VERSION, null, { result ->
            val versionObject = jsonCodec.parseToJsonElement(result).jsonObject
            version = versionObject["version"]?.jsonPrimitive?.content ?: ""
            updateDebugFacilitiesCache()
            synchronized(asyncQueryCompleteLock) {
                asyncQueryVersionComplete = true
                checkReadConfigFromRestApiCompleted()
            }
        }, { })
        apiGet(ApiClient.URI_CONFIG, null, { result ->
            onReloadConfigComplete(result)
            synchronized(asyncQueryCompleteLock) {
                asyncQueryConfigComplete = true
                checkReadConfigFromRestApiCompleted()
            }
        }, { })
        getSystemStatus { info ->
            localDeviceId = info.myID
            coreStartedAt = info.startTime
            urVersionMax = info.urVersionMax
            synchronized(asyncQueryCompleteLock) {
                asyncQuerySystemStatusComplete = true
                checkReadConfigFromRestApiCompleted()
            }
        }
    }

    private fun checkReadConfigFromRestApiCompleted() {
        if (asyncQueryVersionComplete &&
            asyncQueryConfigComplete &&
            asyncQuerySystemStatusComplete
        ) {
            LogV("Reading config from REST completed. Syncthing version is $version")
            // Tell SyncthingService it can transition to State.ACTIVE.
            if (hasShutdown) return
            refreshSmartScope()
            onApiAvailableListener.onApiAvailable()

            if (!smartMonitoring) triggerVersioningCleanupIfNecessary()
        }
    }

    private fun triggerVersioningCleanupIfNecessary() {
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
        var startupCounter = sharedPreferences.getInt(Constants.PREF_APP_START_COUNTER, 0) + 1
        startupCounter = if (startupCounter == Int.MAX_VALUE) 1 else startupCounter
        sharedPreferences.edit()
            .putInt(Constants.PREF_APP_START_COUNTER, startupCounter)
            .apply()
        val shouldRunWorkaround = startupCounter % VERSIONING_CLEANUP_STARTUP_INTERVAL == 0
        if (!shouldRunWorkaround) {
            LogV("Skipping versioning cleanup because it is only triggered every $VERSIONING_CLEANUP_STARTUP_INTERVAL th startup to save resources.")
            return
        }

        // Temporarily lower cleanupIntervalS for every folder to force cleanup after startup.
        setVersioningCleanupIntervalS(VERSIONING_CLEANUP_INTERVAL_S_TEMPORARY)
        restScope.launch {
            delay(VERSIONING_CLEANUP_RESET_DELAY_MS)
            if (hasShutdown) {
                LogV("Skipping resetting the versioning cleanup interval due to hasShutdown == true")
                return@launch
            }
            setVersioningCleanupIntervalS(VERSIONING_CLEANUP_INTERVAL_S_DEFAULT)
        }
    }

    fun reloadConfig() {
        // A ConfigSaved notification can arrive before the POST response. Read it
        // in order with edits so an old GET cannot overwrite a later manual pause.
        restScope.launch {
            try {
                reloadConfigAndWait()
                pauseMonitor?.let { applyCustomRunConditions(it) }
            } catch (_: IOException) {
                Log.w(TAG, "Config refresh deferred")
            }
        }
    }

    internal suspend fun reloadConfigAndWait() = ConditionalPauses.writes.withLock {
        if (hasShutdown) return@withLock
        val result = clientFor(url).get(ApiClient.URI_CONFIG)
        if (!hasShutdown) onReloadConfigComplete(result, reconcile = true)
    }

    private fun onReloadConfigComplete(configResult: String, reconcile: Boolean = false) {
        val parsed = jsonCodec.decodeFromString<Config>(configResult)
        if (reconcile) ConditionalPauses.reconcile(context, parsed.folders, parsed.devices)
        synchronized(configLock) { config = parsed }
        refreshSmartScope()
        Log.d(TAG, "onReloadConfigComplete: Successfully parsed configuration.")
        val confirmedLocalDiscovery = synchronized(configLock) { config?.options?.localAnnounceEnabled }
        if (!hasShutdown && confirmedLocalDiscovery != null) {
            onConfirmedLocalDiscoveryChanged(confirmedLocalDiscovery)
        }

        synchronized(configLock) {
            val logRemoteIgnoredDevices = jsonCodec.encodeToString(config!!.remoteIgnoredDevices)
            if (logRemoteIgnoredDevices != "[]") {
                LogV("ORCC: remoteIgnoredDevices = $logRemoteIgnoredDevices")
            }

            // Loop through devices to get ignoredFolders per device.
            for (device in getDevices(false)) {
                val logIgnoredFolders = jsonCodec.encodeToString(device.ignoredFolders)
                if (logIgnoredFolders != "[]") {
                    LogV("ORCC: device[${device.displayName}].ignoredFolders = $logIgnoredFolders")
                }
            }
        }

        apiGet(ApiClient.URI_PENDING_DEVICES, null, { result ->
            val pendingDevices = jsonCodec.parseToJsonElement(result).jsonObject
            for ((resultDeviceId, deviceValue) in pendingDevices) {
                val pendingDevice = jsonCodec.decodeFromJsonElement<PendingDevice>(deviceValue)
                if (pendingDevice.time == null) {
                    continue
                }
                Log.d(TAG, "ORCC: resultDeviceId = $resultDeviceId ('${pendingDevice.name}')")
                notificationHandler.showDeviceConnectNotification(
                    resultDeviceId,
                    pendingDevice.name,
                    pendingDevice.address
                )
            }
        }, { })
        apiGet(ApiClient.URI_PENDING_FOLDERS, null, { result ->
            val pendingFolders = jsonCodec.parseToJsonElement(result).jsonObject
            for ((resultFolderId, folderValue) in pendingFolders) {
                val offeredBy = folderValue.jsonObject["offeredBy"]?.jsonObject ?: continue
                for ((offeredByDeviceId, offeredByValue) in offeredBy) {
                    val pendingFolder = jsonCodec.decodeFromJsonElement<PendingFolder>(offeredByValue)
                    Log.d(TAG, "ORCC: resultFolderId = $resultFolderId ('${pendingFolder.label}')")
                    val matchingDevice = getDevices(false).firstOrNull {
                        it.deviceID == offeredByDeviceId
                    }
                    if (matchingDevice == null) {
                        Log.w(TAG, "ORCC: No matching device for deviceId=[$offeredByDeviceId]")
                        continue
                    }
                    val isNewFolder = folders.none { it.id == resultFolderId }
                    notificationHandler.showFolderShareNotification(
                        offeredByDeviceId,
                        matchingDevice.displayName,
                        resultFolderId,
                        pendingFolder.label,
                        pendingFolder.receiveEncrypted,
                        isNewFolder
                    )
                }
            }
        }, { })

        // Update cached device and folder information.
        val tmpFolders = folders
        localCompletion.updateFromConfig(tmpFolders)
        remoteCompletion.updateFromConfig(getDevices(true), tmpFolders)

        // Perform first query for remote device status by forcing a cache miss.
        getRemoteDeviceStatus("")

        for (folder in tmpFolders) {
            for (device in folder.getSharedWithDevices()) {
                apiGet(ApiClient.URI_DB_COMPLETION,
                    params("device" to device.deviceID, "folder" to folder.id),
                    { result ->
                        val completionInfo = jsonCodec.decodeFromString<CompletionInfo>(result)
                        LogV("ORCC: /rest/db/completion: folder=${folder.id}" +
                            ", device=${device.displayName}" +
                            ", completion=${completionInfo.completion}" +
                            ", needBytes=${String.format(Locale.getDefault(), "%.0f", completionInfo.needBytes)}" +
                            ", remoteState=${completionInfo.remoteState}")
                        val remoteCompletionInfo = RemoteCompletionInfo()
                        remoteCompletionInfo.completion = completionInfo.completion
                        remoteCompletionInfo.needBytes = completionInfo.needBytes
                        remoteCompletion.setCompletionInfo(device.deviceID, folder.id, remoteCompletionInfo)
                    }, { })
            }
        }
    }

    /**
     * Queries debug facilities available from the currently running syncthing binary
     * if the syncthing binary version changed. First launch of the binary is also
     * considered as a version change.
     * Precondition: [version] read from REST
     */
    private fun updateDebugFacilitiesCache() {
        if (version != PreferenceManager.getDefaultSharedPreferences(context)
                .getString(Constants.PREF_LAST_BINARY_VERSION, "")
        ) {
            // First binary launch or binary upgraded case.
            apiGet(ApiClient.URI_SYSTEM_LOGLEVELS, null, { result ->
                try {
                    val facilitiesToStore = HashSet<String>()
                    val logLevels = jsonCodec.parseToJsonElement(result).jsonObject
                    val jsonFacilities = logLevels["packages"]?.jsonObject
                        ?: throw IllegalStateException("Missing packages in log levels response")
                    for (facilityName in jsonFacilities.keys) {
                        facilitiesToStore.add(facilityName)
                    }
                    PreferenceManager.getDefaultSharedPreferences(context).edit()
                        .putStringSet(Constants.PREF_DEBUG_FACILITIES_AVAILABLE, facilitiesToStore)
                        .apply()

                    // Store current binary version so we will only store this information again
                    // after a binary update.
                    PreferenceManager.getDefaultSharedPreferences(context).edit()
                        .putString(Constants.PREF_LAST_BINARY_VERSION, version)
                        .apply()
                } catch (e: Exception) {
                    Log.w(TAG, "updateDebugFacilitiesCache: Failed to get debug facilities. result=$result", e)
                }
            }, { })
        }
    }

    /**
     * Permanently ignore a device when it tries to connect.
     * Ignored devices will not trigger the "DeviceRejected" event
     * in [EventPoller.onEvent].
     */
    fun ignoreDevice(deviceId: String, deviceName: String?, deviceAddress: String?) {
        synchronized(configLock) {
            // Check if the device has already been ignored.
            for (remoteIgnoredDevice in config!!.remoteIgnoredDevices!!) {
                if (deviceId == remoteIgnoredDevice.deviceID) {
                    // Device already ignored.
                    Log.d(TAG, "Device already ignored [$deviceId]")
                    return
                }
            }

            // Ignore device by moving its corresponding "pendingDevice" entry to
            // a newly created "remoteIgnoredDevice" entry.
            val remoteIgnoredDevice = RemoteIgnoredDevice()
            remoteIgnoredDevice.deviceID = deviceId
            remoteIgnoredDevice.address = deviceAddress ?: ""
            remoteIgnoredDevice.name = deviceName ?: ""
            remoteIgnoredDevice.time = getLocalZonedDateTime()
            config!!.remoteIgnoredDevices!!.add(remoteIgnoredDevice)
            sendConfig()
            Log.d(TAG, "Ignored device [$deviceId]")
        }
    }

    /**
     * Permanently ignore a folder share request.
     * Ignored folders will not trigger the "FolderRejected" event
     * in [EventPoller.onEvent].
     */
    fun ignoreFolder(deviceId: String, folderId: String, folderLabel: String?) {
        synchronized(configLock) {
            for (device in config!!.devices!!) {
                if (deviceId == device.deviceID) {
                    // Check if the folder has already been ignored.
                    for (ignoredFolder in device.ignoredFolders!!) {
                        if (folderId == ignoredFolder.id) {
                            // Folder already ignored.
                            Log.d(TAG, "ignoreFolder: Folder [$folderId] already ignored on device [$deviceId]")
                            return
                        }
                    }

                    // Ignore folder by moving its corresponding "pendingFolder" entry to
                    // a newly created "ignoredFolder" entry.
                    val ignoredFolder = IgnoredFolder()
                    ignoredFolder.id = folderId
                    ignoredFolder.label = folderLabel ?: ""
                    ignoredFolder.time = getLocalZonedDateTime()
                    device.ignoredFolders!!.add(ignoredFolder)
                    LogV("ignoreFolder: device.ignoredFolders = ${jsonCodec.encodeToString(device.ignoredFolders)}")
                    sendConfig()
                    Log.d(TAG, "Ignored folder [$folderId] announced by device [$deviceId]")

                    // Given deviceId handled.
                    break
                }
            }
        }
    }

    /**
     * Undo ignoring devices and folders.
     */
    fun undoIgnoredDevicesAndFolders() {
        Log.d(TAG, "Undo ignoring devices and folders ...")
        synchronized(configLock) {
            config!!.remoteIgnoredDevices!!.clear()
            for (device in config!!.devices!!) {
                device.ignoredFolders!!.clear()
            }
        }
    }

    /**
     * Override folder changes. This is the same as hitting
     * the "override changes" button from the web UI.
     */
    fun overrideChanges(folderId: String) {
        Log.d(TAG, "overrideChanges '$folderId'")
        apiPost(ApiClient.URI_DB_OVERRIDE, params("folder" to folderId))
    }

    /**
     * Rescan all folders
     */
    fun rescanAll() {
        Log.d(TAG, "rescanAll")
        apiPost(ApiClient.URI_DB_SCAN)
    }

    /**
     * Rescans the folder whose configured path equals [folderPath], if any.
     * Used by [SafBridge] to tell the core about forwarded-dir changes that
     * happened without a reliable filesystem notification (SAF pull, config import).
     * No-op when no folder is configured at that path (e.g. folder just removed).
     */
    fun rescanFolderByPath(folderPath: String) {
        val folderId = synchronized(configLock) {
            config?.folders?.firstOrNull { it.path == folderPath }?.id
        }
        if (folderId == null) {
            Log.d(TAG, "rescanFolderByPath: No configured folder at '$folderPath', skipping")
            return
        }
        if (smartMonitoring) {
            restScope.launch { smartScan(folderId) }
            return
        }
        Log.d(TAG, "rescanFolderByPath: '$folderPath' -> folder '$folderId'")
        apiPost(ApiClient.URI_DB_SCAN, params("folder" to folderId))
    }

    /**
     * Revert local folder changes. This is the same as hitting
     * the "Revert local changes" button from the web UI.
     */
    fun revertLocalChanges(folderId: String) {
        Log.d(TAG, "revertLocalChanges '$folderId'")
        apiPost(ApiClient.URI_DB_REVERT, params("folder" to folderId))
    }

    val webGuiUrl: URL
        get() = synchronized(configLock) {
            val gui = config!!.gui
            if (gui?.address == null) {
                Log.e(TAG, "getWebGuiUrl: config.gui.address == null, returning 127.0.0.1:${Constants.DEFAULT_WEBGUI_TCP_PORT}")
                return@synchronized Util.buildWebGuiUrl("127.0.0.1:" + Constants.DEFAULT_WEBGUI_TCP_PORT)
            }
            Util.buildWebGuiUrl(gui.address!!)
        }

    /**
     * Sends current config to Syncthing.
     * Will result in a "ConfigSaved" event.
     * EventPoller will trigger this.reloadConfig().
     */
    fun sendConfig() {
        val jsonConfig: String
        synchronized(configLock) {
            jsonConfig = jsonCodec.encodeToString(config)
        }
        probe?.invalidateConfig()
        apiPost(ApiClient.URI_SYSTEM_CONFIG, null, jsonConfig, onSuccess = { refreshSmartScope() })
        url = webGuiUrl
        onConfigChangedListener.onConfigChanged()
    }

    /**
     * Posts shutdown request.
     * This will cause SyncthingNative to exit and not restart.
     */
    @Synchronized
    fun shutdown() {
        if (hasShutdown) return
        hasShutdown = true
        probe = null
        onSmartActivity = null
        onSmartIndexed = null
        restScope.cancel()
        executorService.shutdownNow()
        val address = url
        shutdownRequest = ownerScope.launch(Dispatchers.IO) {
            try {
                withTimeoutOrNull(SHUTDOWN_TIMEOUT_MS) {
                    ApiClient(httpsCertFile, address, apiKey, maxAttempts = 1,
                        timeoutMs = SHUTDOWN_TIMEOUT_MS, logFailures = false)
                        .post(ApiClient.URI_SYSTEM_SHUTDOWN)
                }
            } catch (_: IOException) {
                // A normal core shutdown may close the connection before the response.
            }
        }
        // Util.killProcess polls via "ps" and must not run on the main thread. Cleaning up a
        // stale versioning "find" helper has no ordering dependency with the shutdown POST.
        // The helper is a child of the syncthing core, so in root mode it runs as root too
        // and both ps and kill must go through the root shell.
        ownerScope.launch(Dispatchers.IO) {
            // Under root, a bare "find" name match would signal every find process on the
            // system. Narrow it down to instances operating on OUR folder paths - the
            // core spawns the versioning helper with the folder as its search root, which
            // covers both live and orphaned leftovers.
            val argFilters: List<String>? = try {
                folders.map { it.path }
            } catch (e: Exception) {
                Log.w(TAG, "shutdown: Failed to collect folder paths for find filter", e)
                null
            }
            if (argFilters != null) {
                Util.killProcess(VERSIONING_CLEANUP_PROCESS_NAME, runAsRoot, argFilters)
            } else if (!runAsRoot) {
                // Config unavailable: keep the UID-scoped (safe) non-root cleanup, but
                // never fall back to an unfiltered root kill of every "find" process.
                Util.killProcess(VERSIONING_CLEANUP_PROCESS_NAME)
            }
        }
    }

    /** Drain the one-shot POST before the GUI port may be reused by another core. */
    suspend fun awaitShutdown() {
        val job = shutdownRequest ?: return
        if (withTimeoutOrNull(SHUTDOWN_TIMEOUT_MS) { job.join() } == null) job.cancel()
    }

    val folders: List<Folder>
        get() {
            val folders: List<Folder> = synchronized(configLock) {
                deepCopy(config!!.folders!!)
            }
            for (folder in folders) {
                if (folder.path.startsWith("~/")) {
                    folder.path = folder.path.replaceFirst("^~".toRegex(), FileUtils.getSyncthingTildeAbsolutePath())
                }
            }
            Collections.sort(folders, Folder.LABEL_COMPARATOR)
            return folders
        }

    /**
     * Looks a folder up in the live config WITHOUT the deep copy [getFolderByID] performs.
     *
     * This is the hot path for event handling (setLocalFolderLastItemFinished,
     * setRemoteCompletionInfo, folder status refresh): the full-config Gson deep copy used to
     * run once per event on the main thread and was a measurable source of scroll jank during
     * active syncs. Callers MUST treat the result as read-only - it is shared with the live
     * config. Returns null when the config is not loaded or the id is unknown.
     */
    internal fun findFolderReadonly(folderID: String): Folder? {
        if (Constants.ENABLE_TEST_DATA && folderID == "abcd-efgh") {
            val folder = Folder()
            folder.id = "abcd-efgh"
            folder.label = "label_abcd-efgh"
            folder.path = "/storage/emulated/0/testdata"
            folder.type = Constants.FOLDER_TYPE_SEND_RECEIVE
            return folder
        }

        synchronized(configLock) {
            return config?.folders?.firstOrNull { it.id == folderID }
        }
    }

    fun getFolderByID(folderID: String): Folder? {
        if (Constants.ENABLE_TEST_DATA && folderID == "abcd-efgh") {
            val folder = Folder()
            folder.id = "abcd-efgh"
            folder.label = "label_abcd-efgh"
            folder.path = "/storage/emulated/0/testdata"
            folder.type = Constants.FOLDER_TYPE_SEND_RECEIVE
            return folder
        }

        for (folder in folders) {
            if (folder.id == folderID) {
                return folder
            }
        }
        return null
    }

    /**
     * This is only used for new folder creation, see FolderActivity.
     */
    fun addFolder(folder: Folder) {
        synchronized(configLock) {
            // Replace an existing folder with the same id instead of adding a
            // duplicate (e.g. when the user saves twice).
            removeFolderInternal(folder.id)
            // Add the new folder to the model.
            config!!.folders!!.add(folder)
            // Send model changes to syncthing, does not require a restart.
            sendConfig()
        }
    }

    /** Adds/replaces a folder and waits until Syncthing accepts the new config. */
    suspend fun addFolderAndWait(folder: Folder) = ConditionalPauses.writes.withLock {
        val updated = copyConfigForEdit()
        val folders = updated.folders ?: throw IOException("Syncthing config has no folder list")
        folders.removeAll { it.id == folder.id }
        folders.add(deepCopy(folder))
        val batch = ConditionalPauses.Batch(context)
        batch.removed(Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id)
        postConfigAndWait(updated, batch)
    }

    /** Replaces a folder and waits until Syncthing accepts the new config. */
    suspend fun updateFolderAndWait(folder: Folder) {
        addFolderAndWait(folder)
    }

    /**
     * Removes a folder only after the core has acknowledged the config. The in-memory config
     * remains unchanged on REST failure, allowing the UI to keep the bridge and its data.
     */
    suspend fun removeFolderAndWait(id: String) = ConditionalPauses.writes.withLock {
        val updated = copyConfigForEdit()
        val folders = updated.folders ?: throw IOException("Syncthing config has no folder list")
        folders.removeAll { it.id == id }
        val batch = ConditionalPauses.Batch(context)
        batch.removed(Constants.PREF_OBJECT_PREFIX_FOLDER + id)
        postConfigAndWait(updated, batch)
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(ShareActivity.PREF_FOLDER_SAVED_SUBDIRECTORY + id)
            .apply()
    }

    internal suspend fun removeDeviceAndWait(id: String) = ConditionalPauses.writes.withLock {
        val updated = copyConfigForEdit()
        val devices = updated.devices ?: throw IOException("Syncthing config has no device list")
        devices.removeAll { it.deviceID == id }
        val batch = ConditionalPauses.Batch(context)
        batch.removed(Constants.PREF_OBJECT_PREFIX_DEVICE + id)
        postConfigAndWait(updated, batch)
    }

    private fun copyConfigForEdit(): Config = synchronized(configLock) {
        val current = config ?: throw IOException("Syncthing config is not loaded")
        deepCopy(current)
    }

    private suspend fun postConfigAndWait(updated: Config, batch: ConditionalPauses.Batch? = null) {
        if (hasShutdown) throw IOException("Core is stopping")
        val currentUrl = url
        probe?.invalidateConfig()
        clientFor(currentUrl).post(
            ApiClient.URI_SYSTEM_CONFIG,
            body = jsonCodec.encodeToString(updated),
        )
        batch?.confirmed()
        synchronized(configLock) {
            // Folder and device writes never edit the GUI endpoint. Keep the
            // active connection, which may differ from the advertised address.
            config = updated
        }
        refreshSmartScope()
        onConfigChangedListener.onConfigChanged()
    }

    fun updateFolder(newFolder: Folder) {
        synchronized(configLock) {
            removeFolderInternal(newFolder.id)
            config!!.folders!!.add(newFolder)
            sendConfig()
        }
    }

    fun removeFolder(id: String) {
        synchronized(configLock) {
            removeFolderInternal(id)
            // localCompletion will be updated after the ConfigSaved event.
            // remoteCompletion will be updated after the ConfigSaved event.
            sendConfig()
            // Remove saved data from share activity for this folder.
        }
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(ShareActivity.PREF_FOLDER_SAVED_SUBDIRECTORY + id)
            .apply()
    }

    private fun removeFolderInternal(id: String) {
        synchronized(configLock) {
            val iterator = config!!.folders!!.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().id == id) {
                    iterator.remove()
                    break
                }
            }
        }
    }

    /**
     * Returns a list of all existing devices.
     *
     * @param includeLocal True if the local device should be included in the result.
     */
    fun getDevices(includeLocal: Boolean): List<Device> {
        val devices = synchronized(configLock) {
            deepCopy(config!!.devices!!)
        }

        val iterator = devices.iterator()
        while (iterator.hasNext()) {
            val device = iterator.next()
            val isLocalDevice = localDeviceId == device.deviceID
            if (!includeLocal && isLocalDevice) {
                iterator.remove()
                break
            }
        }
        return devices
    }

    val localDevice: Device
        get() {
            val devices = getDevices(true)
            if (devices.isEmpty()) {
                throw RuntimeException("RestApi.getLocalDevice: devices is empty.")
            }
            LogV("getLocalDevice: Looking for local device ID $localDeviceId")
            for (d in devices) {
                if (d.deviceID == localDeviceId) {
                    return deepCopy(d)
                }
            }
            throw RuntimeException("RestApi.getLocalDevice: Failed to get the local device crucial to continuing execution.")
        }

    /**
     * Adds or updates a device identified by its device ID.
     */
    fun updateDevice(newDevice: Device) {
        synchronized(configLock) {
            removeDeviceInternal(newDevice.deviceID)
            config!!.devices!!.add(newDevice)
            sendConfig()
        }
    }

    fun removeDevice(deviceId: String) {
        synchronized(configLock) {
            removeDeviceInternal(deviceId)
            // remoteCompletion will be updated after the ConfigSaved event.
            sendConfig()
        }
    }

    private fun removeDeviceInternal(deviceId: String) {
        synchronized(configLock) {
            val iterator = config!!.devices!!.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().deviceID == deviceId) {
                    iterator.remove()
                    break
                }
            }
        }
    }

    val options: Options
        get() = synchronized(configLock) {
            deepCopy(config!!.options!!)
        }

    val gui: Gui
        get() = synchronized(configLock) {
            deepCopy(config!!.gui!!)
        }

    fun editSettings(newGui: Gui, newOptions: Options) {
        synchronized(configLock) {
            config!!.gui = newGui
            config!!.options = newOptions
        }
    }

    fun updateGui(newGui: Gui) {
        synchronized(configLock) {
            config!!.gui = newGui
            sendConfig()
        }
    }

    /**
     * Requests and parses information about current system status and resource usage.
     */
    fun getSystemStatus(listener: OnResultListener1<SystemStatus>) {
        apiGet(ApiClient.URI_SYSTEM_STATUS, null, { result ->
            try {
                val systemStatus = jsonCodec.decodeFromString<SystemStatus>(result)
                listener.onResult(systemStatus)
            } catch (e: Exception) {
                Log.e(TAG, "getSystemStatus: Parsing REST API result failed. result=$result", e)
            }
        }, { })
    }

    /**
     * Suspend variant of [getSystemStatus] for coroutine callers (phase6b). Throws
     * [IOException] on transport failure and [Exception]-subclasses on parse failure.
     */
    suspend fun fetchSystemStatus(): SystemStatus {
        val result = clientFor(url).get(ApiClient.URI_SYSTEM_STATUS)
        return jsonCodec.decodeFromString(result)
    }

    /**
     * Suspend refresh of the remote device status caches: fetches connections (with
     * transfer-rate calculation) and device last-seen stats, updating the caches so
     * subsequent [getRemoteDeviceStatus] / [getRemoteDeviceCompletion] reads are fresh.
     * Polling callers (StatusPage, HomeDataHost) use this instead of the old
     * cache-miss-triggered fire-and-forget path.
     */
    suspend fun refreshRemoteDeviceStatuses() {
        val connections = jsonCodec.decodeFromString<Connections>(
            clientFor(url).get(ApiClient.URI_CONNECTIONS)
        )
        calculateConnectionStats(connections)
        storeDeviceStatuses(connections)
        onTotalSyncCompletionChange()

        storeDeviceLastSeenStats(
            clientFor(url).get(ApiClient.URI_STATS_DEVICE)
        )
    }

    private fun storeDeviceStatuses(connections: Connections) {
        val connectionsMap = connections.connections ?: return
        for (e in connectionsMap.entries) {
            remoteCompletion.setDeviceStatus(e.key, e.value)
        }
    }

    private fun storeDeviceLastSeenStats(result: String) {
        val deviceStats = jsonCodec.parseToJsonElement(result).jsonObject
        for ((resultDeviceId, statValue) in deviceStats) {
            val deviceStat = jsonCodec.decodeFromJsonElement<DeviceStat>(statValue)
            PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putString(Constants.PREF_CACHE_DEVICE_LASTSEEN_PREFIX + resultDeviceId, deviceStat.lastSeen)
                .apply()
        }
    }

    val isConfigLoaded: Boolean
        get() = synchronized(configLock) {
            config != null
        }

    /**
     * Requests locally discovered devices.
     */
    fun getDiscoveredDevices(listener: OnResultListener1<Map<String, DiscoveredDevice>>) {
        apiGet(ApiClient.URI_SYSTEM_DISCOVERY, null, { result ->
            val discoveredDevices: MutableMap<String, DiscoveredDevice> =
                jsonCodec.decodeFromString(result)
            if (Constants.ENABLE_TEST_DATA) {
                val fakeDiscoveredDevice = DiscoveredDevice()
                fakeDiscoveredDevice.addresses = arrayOf("tcp4://192.168.178.10:40004")
                discoveredDevices[TestData.DEVICE_A_ID] = fakeDiscoveredDevice
                discoveredDevices[TestData.DEVICE_B_ID] = fakeDiscoveredDevice
            }
            listener.onResult(discoveredDevices)
        }, { })
    }

    /**
     * Requests ignore list for given folder.
     */
    fun getFolderIgnoreList(folderId: String, listener: OnResultListener1<FolderIgnoreList>) {
        apiGet(ApiClient.URI_DB_IGNORES, params("folder" to folderId), { result ->
            val folderIgnoreList = jsonCodec.decodeFromString<FolderIgnoreList>(result)
            listener.onResult(folderIgnoreList)
        }, { })
    }

    /**
     * Posts ignore list for given folder.
     */
    fun postFolderIgnoreList(folderId: String, ignore: Array<String>) {
        val folderIgnoreList = FolderIgnoreList()
        folderIgnoreList.ignore = ignore
        apiPost(ApiClient.URI_DB_IGNORES, params("folder" to folderId),
            jsonCodec.encodeToString(folderIgnoreList))
    }

    /** Posts ignore rules and returns only after the REST endpoint accepts them. */
    suspend fun postFolderIgnoreListAndWait(folderId: String, ignore: Array<String>) {
        val folderIgnoreList = FolderIgnoreList().apply { this.ignore = ignore }
        clientFor(url).post(
            ApiClient.URI_DB_IGNORES,
            params("folder" to folderId),
            jsonCodec.encodeToString(folderIgnoreList),
        )
    }

    /**
     * Returns status information about the device with the given id from cache.
     * Set deviceId to "" to query status for an initially empty cache.
     */
    fun getRemoteDeviceStatus(deviceId: String): Connection {
        val cacheEntry = remoteCompletion.getDeviceStatus(deviceId)
        if (cacheEntry.at.isEmpty()) {
            // Cache miss. Query the required information so it will be available
            // on a future call to this function.
            if (deviceId.isNotEmpty()) {
                LogV("getRemoteDeviceStatus: Cache miss, deviceId=\"$deviceId\". Performing query.")
            }
            apiGet(ApiClient.URI_CONNECTIONS, null, { result ->
                // We got connection status information for ALL devices instead of one.
                // It does not hurt storing all of them.
                val connections = jsonCodec.decodeFromString<Connections>(result)
                calculateConnectionStats(connections)
                storeDeviceStatuses(connections)
                onTotalSyncCompletionChange()
            }, { })
            apiGet(ApiClient.URI_STATS_DEVICE, null, { result ->
                // We got the last seen timestamp for ALL devices - including the local
                // device - instead of one. It does not hurt storing all of them.
                storeDeviceLastSeenStats(result)
            }, { })
        }
        return cacheEntry
    }

    fun getRemoteDeviceCompletion(deviceId: String): Int {
        return remoteCompletion.getDeviceCompletion(deviceId)
    }

    fun getRemoteDeviceNeedBytes(deviceId: String): Double {
        return remoteCompletion.getDeviceNeedBytes(deviceId)
    }

    val totalConnectionStatistic: Connection
        get() {
            val prevConnections = previousConnections ?: return Connection()
            return deepCopy(prevConnections.total!!)
        }

    /**
     * Calculate transfer rates for each remote device connection and the "total device" stats.
     */
    private fun calculateConnectionStats(connections: Connections) {
        val now = System.currentTimeMillis()
        val msElapsed = now - previousConnectionTime
        var connections = connections
        if (msElapsed < Constants.REST_UPDATE_INTERVAL) {
            connections = deepCopy(previousConnections!!)
            return
        }

        previousConnectionTime = now
        val connectionsMap = connections.connections!!
        for (e in connectionsMap.entries) {
            val prev: Connection = previousConnections?.connections?.get(e.key) ?: Connection()
            e.value.setTransferRate(prev, msElapsed)
        }
        val prev = previousConnections?.total ?: Connection()
        connections.total!!.setTransferRate(prev, msElapsed)
        previousConnections = connections
    }

    /**
     * Returns overall sync completion percentage representing all
     * currently running folder and device transfers.
     * Folder percentage means we are currently pulling changes from remotes.
     * Device percentage means remotes currently pull changes from us.
     * Uses cached stats instead of performing REST queries.
     */
    fun getTotalSyncCompletion(): Int {
        val totalDeviceCompletion = remoteCompletion.getTotalDeviceCompletion()
        if (totalDeviceCompletion == -1) {
            // Total sync completion is not applicable because there are no devices or no devices are connected.
            return -1
        }

        val totalFolderCompletion = localCompletion.getTotalFolderCompletion()

        // Calculate overall sync completion percentage.
        val totalSyncCompletion: Int = if (totalFolderCompletion == 100) {
            totalDeviceCompletion
        } else {
            Math.floor((totalFolderCompletion + totalDeviceCompletion).toDouble() / 2).toInt()
        }

        // Filter invalid percentage values.
        return totalSyncCompletion.coerceIn(0, 100)
    }

    /**
     * Retrieves the events that have accumulated since the given event id.
     *
     * The OnReceiveEventListeners onEvent method is called for each event.
     */
    fun getEvents(sinceId: Long, limit: Long, listener: OnReceiveEventListener) {
        val params = params("since" to sinceId.toString(), "limit" to limit.toString())
        val targetUrl = url
        restScope.launch {
            val events = try {
                val result = clientFor(targetUrl).get(ApiClient.URI_EVENTS, params)
                // Parsing a large event batch is CPU work, not a UI operation.
                // Only delivery/state mutation stays on the original restScope.
                withContext(Dispatchers.Default) {
                    val batch = jsonCodec.parseToJsonElement(result) as? JsonArray
                        ?: throw SerializationException("Expected an event array")
                    batch.mapNotNull { element ->
                        try {
                            jsonCodec.decodeFromJsonElement<Event>(element) to element
                        } catch (ex: SerializationException) {
                            Log.e(TAG, "getEvents: Skipping malformed event", ex)
                            null
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                listener.onError()
                return@launch
            } catch (e: SerializationException) {
                Log.e(TAG, "getEvents: Invalid event batch", e)
                listener.onError()
                return@launch
            }
            var lastId = 0L
            for ((index, entry) in events.withIndex()) {
                // Give input/frames a chance to run between chunks without
                // changing event order or concurrently mutating cached state.
                if (index % 16 == 0) yield()
                val (event, eventElement) = entry
                try {
                    if (lastId < event.id) {
                        lastId = event.id.toLong()
                    }
                    listener.onEvent(event, eventElement)
                } catch (ex: SerializationException) {
                    Log.e(TAG, "getEvents: Skipping event due to SerializationException, raw=[$eventElement]", ex)
                }
            }

            listener.onDone(lastId)
        }
    }

    /**
     * Returns status information about the folder with the given id from cache.
     */
    fun getFolderStatus(folderId: String): LocalCompletion.FolderStatusEntry {
        val cacheEntry = localCompletion.getFolderStatus(folderId)
        if (cacheEntry.folderStatus.stateChanged.isEmpty()) {
            // Cache miss because we haven't received a "FolderSummary" event yet.
            // Query the required information so it will be available on a future call
            // to this function.
            LogV("getFolderStatus: Cache miss, folderId=\"$folderId\". Performing query.")
            apiGet(ApiClient.URI_DB_STATUS, params("folder" to folderId), { result ->
                val folder = findFolderReadonly(folderId)
                if (folder == null) {
                    Log.e(TAG, "getFolderStatus#onResult: folderId == null")
                    return@apiGet
                }
                localCompletion.setFolderStatus(
                    folderId,
                    folder.paused,
                    jsonCodec.decodeFromString<FolderStatus>(result)
                )
            }, { })
        }
        return cacheEntry
    }

    private fun sendBroadcastToApps(intent: Intent) {
        val packageIdList = arrayOf(
            // "com.example.syncthingreceiver",
            "org.decsync.cc"
        )
        // intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        for (packageId in packageIdList) {
            intent.setPackage(packageId)
            (context.applicationContext as SyncthingApp).sendBroadcast(intent, PERMISSION_RECEIVE_SYNC_STATUS)
        }
    }

    fun sendBroadcastFolderSyncComplete(deviceId: String?, folder: Folder, folderState: String?) {
        val intent = Intent()
        intent.action = ACTION_NOTIFY_FOLDER_SYNC_COMPLETE
        intent.putExtra("deviceId", deviceId)
        intent.putExtra("folderId", folder.id)
        intent.putExtra("folderLabel", folder.label)
        intent.putExtra("folderPath", folder.path)
        intent.putExtra("folderState", folderState)
        sendBroadcastToApps(intent)
    }

    /**
     * Updates cached folder and device completion info according to event data.
     */
    fun setLocalFolderStatus(folderId: String?, folderStatus: FolderStatus) {
        localCompletion.setFolderStatus(folderId ?: return, folderStatus)
        onTotalSyncCompletionChange()
    }

    fun setLocalFolderLastItemFinished(
        folderId: String?,
        lastItemFinishedAction: String?,
        lastItemFinishedItem: String?,
        lastItemFinishedTime: String?
    ) {
        val fId = folderId ?: return
        // lastItemFinishedAction RAW data from Syncthing:
        // update: A file was changed or deleted
        //
        // The File.exists() below is a filesystem stat per event; it used to run on the main
        // thread (EventPoller callbacks) and stalled frames during active syncs. Offload the
        // whole cache update to the single-thread executor like the conflict-file scans; the
        // UI picks the result up on the next read, a few ms later.
        executorService.execute {
            if (hasShutdown || executorService.isShutdown) {
                return@execute
            }
            var realLastItemFinishedAction = lastItemFinishedAction

            // Check if the file was updated or deleted in reality.
            if (lastItemFinishedAction == "update") {
                val folder = findFolderReadonly(fId)
                if (!(folder == null || folder.path == null)) {
                    val fileExists = File(folder.path + "/" + lastItemFinishedItem).exists()
                    if (!fileExists) {
                        realLastItemFinishedAction = "delete"
                    }
                }
            }
            localCompletion.setLastItemFinished(
                fId,
                realLastItemFinishedAction ?: "",
                lastItemFinishedItem ?: "",
                lastItemFinishedTime ?: ""
            )
        }
    }

    fun setRemoteCompletionInfo(deviceId: String?, folderId: String?, needBytes: Double?, completion: Double?) {
        val fId = folderId ?: run {
            Log.e(TAG, "setRemoteCompletionInfo: folderId == null")
            return
        }
        val folder = findFolderReadonly(fId)
        if (folder == null) {
            Log.e(TAG, "setRemoteCompletionInfo: folderId == null")
            return
        }
        val remoteCompletionInfo = RemoteCompletionInfo()
        if (folder.paused) {
            // Fixes issue where device sync percentage is displayed 50% on wrapper UI
            // and 100% on Web UI if there are at least two folders syncing with the same
            // device and at least one of them is paused. This is caused by EventPoller
            // telling us a paused folder to be 0% complete. To get consistent UI output,
            // we assume 100% completion for paused folders.
            LogV("setRemoteCompletionInfo: Paused folder \"$folderId\" - got ${remoteCompletionInfo.completion}%, passing on 100%")
            remoteCompletionInfo.completion = 100.0
            remoteCompletionInfo.needBytes = 0.0
        } else {
            remoteCompletionInfo.completion = completion ?: 0.0
            remoteCompletionInfo.needBytes = needBytes ?: 0.0
        }
        val dId = deviceId
        if (dId != null) {
            remoteCompletion.setCompletionInfo(dId, fId, remoteCompletionInfo)
        }
        onTotalSyncCompletionChange()

        // Check if a folder completed synchronization on the local or a remote device.
        // Plan finisher workloads that need to run after folder completion.
        // They will be offloaded to a separate thread later.
        var conflictScan: LocalCompletion.ConflictScan? = null
        var planOnFolderSyncCompleted = false

        val cacheEntry = localCompletion.getFolderStatus(folderId)
        val folderStatus = cacheEntry.folderStatus
        val folderIsSyncing = folderStatus.state.contains("sync")
        if (remoteCompletionInfo.completion == 100.0) {
            if (!folderIsSyncing) {
                if (folder.path.isNotEmpty()) {
                    conflictScan = localCompletion.beginConflictScan(fId, folder.path, folderStatus.sequence)
                }

                val cachedFolderStatus = cacheEntry.cachedFolderStatus
                if (!smartMonitoring && cachedFolderStatus.remoteIndexUpdated) {
                    localCompletion.setRemoteIndexUpdated(folderId, false)
                    planOnFolderSyncCompleted = true
                }
            }
        }

        // Execute planned workloads.
        if (hasShutdown || executorService.isShutdown) {
            conflictScan?.let { localCompletion.finishConflictScan(it, null) }
            // We are on the way to shutdown SyncthingNative.
            return
        }
        if (conflictScan == null && !planOnFolderSyncCompleted) {
            // No work to do.
            return
        }

        try {
            executorService.execute {
                if (hasShutdown) {
                    conflictScan?.let { localCompletion.finishConflictScan(it, null) }
                    return@execute
                }

                conflictScan?.let { scan ->
                    val files = try {
                        Util.getSyncConflictFilesChecked(scan.path)
                    } catch (e: Exception) {
                        Log.w(TAG, "Conflict scan failed", e)
                        null
                    }
                    localCompletion.finishConflictScan(scan, files)
                }

                if (planOnFolderSyncCompleted) {
                    onFolderSyncCompleted(folder, folderStatus.state, deviceId)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            conflictScan?.let { localCompletion.finishConflictScan(it, null) }
            if (!hasShutdown) Log.w(TAG, "Folder completion work rejected", e)
        }
    }

    internal var completionScript: (String, Array<String>) -> Unit = Util::runScriptSet

    fun onFolderSyncCompleted(folder: Folder, folderState: String?, deviceId: String?) {
        Log.d(TAG, "onFolderSyncCompleted: Completed folder=[${folder.id}]")

        // Run folder script set if enabled by user pref.
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
        val folderRunScriptEnabled = sharedPreferences.getBoolean(
            Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id), false
        )
        if (folderRunScriptEnabled) {
            completionScript(
                folder.path + "/" + Constants.FILENAME_STFOLDER,
                arrayOf("sync_complete")
            )
        }

        // Notify listening third-party apps.
        sendBroadcastFolderSyncComplete(deviceId, folder, folderState)
    }

    fun setRemoteIndexUpdated(deviceId: String, folderId: String, remoteIndexUpdated: Boolean) {
        localCompletion.setRemoteIndexUpdated(folderId, remoteIndexUpdated)
    }

    fun updateLocalFolderPause(folderId: String?, newPaused: Boolean) {
        // Clear status cache when pausing or resuming the folder.
        localCompletion.setFolderStatus(folderId ?: return, newPaused, FolderStatus())
    }

    fun updateLocalFolderState(folderId: String?, newState: String?) {
        val id = folderId ?: return
        val cacheEntry = localCompletion.getFolderStatus(id)
        localCompletion.setFolderStatus(id, cacheEntry.folderStatus.copy(state = newState ?: ""))
    }

    fun updateRemoteDeviceConnected(deviceId: String?, newConnected: Boolean) {
        val cacheEntry = remoteCompletion.getDeviceStatus(deviceId ?: return)
        cacheEntry.connected = newConnected
        remoteCompletion.setDeviceStatus(deviceId, cacheEntry)
        onTotalSyncCompletionChange()
    }

    fun updateRemoteDevicePaused(deviceId: String?, newPaused: Boolean) {
        val cacheEntry = remoteCompletion.getDeviceStatus(deviceId ?: return)
        cacheEntry.connected = false
        cacheEntry.paused = newPaused
        remoteCompletion.setDeviceStatus(deviceId, cacheEntry)
        onTotalSyncCompletionChange()
    }

    /**
     * Returns prettyfied usage report.
     */
    fun getUsageReport(listener: OnResultListener1<String>) {
        apiGet(ApiClient.URI_REPORT, null, { result ->
            listener.onResult(prettyJson.encodeToString(jsonCodec.parseToJsonElement(result)))
        }, { })
    }

    fun isUsageReportingAccepted(): Boolean {
        val options = options
        if (options == null) {
            Log.e(TAG, "isUsageReportingAccepted called while options == null")
            return false
        }
        return options.isUsageReportingAccepted(urVersionMax!!)
    }

    fun isUsageReportingDecided(): Boolean {
        val options = options
        if (options == null) {
            Log.e(TAG, "isUsageReportingDecided called while options == null")
            return true
        }
        return options.isUsageReportingDecided(urVersionMax!!)
    }

    fun setUsageReporting(acceptUsageReporting: Boolean) {
        val options = options
        if (options == null) {
            Log.e(TAG, "setUsageReporting called while options == null")
            return
        }
        options.urAccepted = if (acceptUsageReporting) urVersionMax!! else Options.USAGE_REPORTING_DENIED
        synchronized(configLock) {
            config!!.options = options
        }
    }

    fun downloadSupportBundle(targetFile: File, listener: OnResultListener1<Boolean>?) {
        apiGet(ApiClient.URI_DEBUG_SUPPORT, null, { result ->
            var failSuccess = true
            LogV("downloadSupportBundle: Writing '${targetFile.path}' ...")
            var fileOutputStream: FileOutputStream? = null
            try {
                if (!targetFile.exists()) {
                    targetFile.createNewFile()
                }
                fileOutputStream = FileOutputStream(targetFile)
                fileOutputStream.write(result.toByteArray(StandardCharsets.ISO_8859_1)) // Do not use UTF-8 here because the ZIP would be corrupted.
                fileOutputStream.flush()
            } catch (e: IOException) {
                Log.w(TAG, "downloadSupportBundle: Failed to write '${targetFile.path}' #1", e)
                failSuccess = false
            } finally {
                try {
                    fileOutputStream?.close()
                } catch (e: IOException) {
                    Log.e(TAG, "downloadSupportBundle: Failed to write '${targetFile.path}' #2", e)
                    failSuccess = false
                }
            }
            listener?.onResult(failSuccess)
        }, { })
    }

    /**
     * Event triggered by [RunConditionMonitor] routed here through [SyncthingService].
     */
    fun applyCustomRunConditions(runConditionMonitor: RunConditionMonitor) {
        pauseMonitor = runConditionMonitor
        if (!isConfigLoaded || hasShutdown) return
        restScope.launch {
            try {
                applyPausesAndWait(runConditionMonitor)
            } catch (_: IOException) {
                Log.w(TAG, "Could not apply object run conditions")
                if (!hasShutdown) runConditionMonitor.pauseWriteFailed(this@RestApi)
            }
        }
    }

    private var pauseMonitor: RunConditionMonitor? = null

    internal suspend fun applyPausesAndWait(monitor: RunConditionMonitor) =
        ConditionalPauses.writes.withLock {
            if (hasShutdown) return@withLock
            val updated = copyConfigForEdit()
            val batch = ConditionalPauses.Batch(context)
            for (folder in updated.folders.orEmpty()) {
                val key = Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id
                folder.paused = batch.automatic(key, folder.paused, monitor.pauseFor(key, folder.paused))
            }
            for (device in updated.devices.orEmpty()) {
                if (device.deviceID == localDeviceId) continue
                val key = Constants.PREF_OBJECT_PREFIX_DEVICE + device.deviceID
                device.paused = batch.automatic(key, device.paused, monitor.pauseFor(key, device.paused))
            }
            if (batch.changed) postConfigAndWait(updated, batch)
        }

    internal suspend fun editFolderAndWait(folder: Folder, pause: Boolean?) =
        ConditionalPauses.writes.withLock {
            val updated = copyConfigForEdit()
            val folders = updated.folders ?: throw IOException("Missing folders")
            val latest = folders.firstOrNull { it.id == folder.id } ?: throw IOException("Missing folder")
            val key = Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id
            val batch = ConditionalPauses.Batch(context)
            val replacement = deepCopy(folder)
            replacement.paused = batch.edited(key, latest.paused, pause, pauseMonitor?.getCustomSyncConditionsPause(key))
            folders[folders.indexOf(latest)] = replacement
            postConfigAndWait(updated, batch)
        }

    internal suspend fun editDeviceAndWait(device: Device, pause: Boolean?) =
        ConditionalPauses.writes.withLock {
            val updated = copyConfigForEdit()
            val devices = updated.devices ?: throw IOException("Missing devices")
            val latest = devices.firstOrNull { it.deviceID == device.deviceID }
            val key = Constants.PREF_OBJECT_PREFIX_DEVICE + device.deviceID
            val batch = ConditionalPauses.Batch(context)
            val replacement = deepCopy(device)
            replacement.paused = batch.edited(key, latest?.paused ?: device.paused, pause,
                pauseMonitor?.getCustomSyncConditionsPause(key))
            devices.removeAll { it.deviceID == device.deviceID }
            devices.add(replacement)
            postConfigAndWait(updated, batch)
        }

    private fun setVersioningCleanupIntervalS(cleanupIntervalS: Int) {
        synchronized(configLock) {
            for (folder in config!!.folders!!) {
                folder.versioning!!.cleanupIntervalS = cleanupIntervalS
            }
            LogV("Set VersioningCleanupIntervalS to $cleanupIntervalS")
            sendConfig()
        }
    }

    private fun onTotalSyncCompletionChange() {
        val onlineDeviceCount = remoteCompletion.getOnlineDeviceCount()
        val totalSyncCompletion = getTotalSyncCompletion()
        if (onlineDeviceCount == lastOnlineDeviceCount &&
            totalSyncCompletion == lastTotalSyncCompletion
        ) {
            return
        }
        mutableTotalSyncCompletion.value = totalSyncCompletion
        notificationHandler.updatePersistentNotification(
            context as SyncthingService,
            false, // Do not persist previous notification text.
            onlineDeviceCount,
            totalSyncCompletion
        )
        lastOnlineDeviceCount = onlineDeviceCount
        lastTotalSyncCompletion = totalSyncCompletion
    }

    /**
     * Builds the query parameter map for [ApiClientBridge] calls. Replaces the former
     * ImmutableMap.of usage (guava is being phased out in phase8); LinkedHashMap is fine
     * as query parameter order carries no meaning.
     */
    private fun params(vararg pairs: Pair<String, String>): Map<String, String> {
        return mapOf(*pairs)
    }

    private fun LogV(logMessage: String) {
        if (enableVerboseLog) {
            Log.v(TAG, logMessage)
        }
    }
}
