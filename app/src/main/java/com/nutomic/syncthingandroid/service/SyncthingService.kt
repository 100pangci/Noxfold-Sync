package com.nutomic.syncthingandroid.service

import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.os.IBinder
import android.util.Log
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.http.ApiClient
import com.nutomic.syncthingandroid.util.ConfigRouter
import com.nutomic.syncthingandroid.util.ConfigXml
import com.nutomic.syncthingandroid.util.PermissionUtil
import com.nutomic.syncthingandroid.util.RootAccess
import com.nutomic.syncthingandroid.util.Util
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.HashSet
import com.nutomic.syncthingandroid.util.JobUtils
import android.os.SystemClock
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "SyncthingService"

/**
 * Serializes one blocking binary lifecycle operation (startup stale-binary cleanup or
 * shutdown kill/join) through [mutex] and executes it on [dispatcher].
 *
 * This preserves the semantics of the previous single-thread executor: a startup cleanup
 * and a shutdown kill can never overlap, and multiple requests run in submission order
 * (the coroutine [Mutex] serves waiters FIFO). [dispatcher] is injectable for tests.
 */
internal suspend fun <T> runBinaryWorkSerialized(
    mutex: Mutex,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    block: suspend () -> T,
): T = mutex.withLock { withContext(dispatcher) { block() } }

/**
 * Interval in ms, at which connections to the web gui are performed on first start
 * to find out if it's online.
 */
private const val WEB_GUI_POLL_INTERVAL = 150L

/**
 * Holds the native syncthing instance and provides an API to access it.
 */
class SyncthingService : Service() {

    companion object {
        const val ACTION_SYNC_ONCE = ".SyncthingService.SYNC_ONCE"
        const val ACTION_JOB = ".SyncthingService.JOB"
        // Android can recreate the service while its predecessor is still joining its child.
        private val shutdownMutex = Mutex()
        private var current: SyncthingService? = null
        internal fun dispatchJob(token: Long): Boolean {
            val owner = current ?: return false
            val monitor = owner.runConditionMonitor ?: return false
            owner.serviceScope.launch(Dispatchers.Main) {
                if (current === owner && JobUtils.runtime(owner).getLong(JobUtils.TOKEN, 0) == token)
                    monitor.jobFired()
            }
            return true
        }

        /**
         * True while a [SyncthingService] instance exists, i.e. between onCreate and
         * onDestroy. Quick settings tiles run in this process and use it to decide
         * whether the app is running.
         */
        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * Delay before retrying a deferred shutdown or re-applying certificate changes.
         */
        private const val SHUTDOWN_RETRY_DELAY_MS = 1000L

        /**
         * Upper bound for deferring an ACTION_RESTART while State.STARTING, so a stuck
         * startup cannot queue retries forever.
         */
        private const val MAX_RESTART_RETRIES = 30

        /**
         * Upper bound for retrying a startup whose WebUI port stayed occupied after the
         * stale-binary kill (see [onWebUiPortOccupied]).
         */
        private const val MAX_PORT_BUSY_RETRIES = 2

        /** Intent action to perform a Syncthing restart. */
        const val ACTION_RESTART = ".SyncthingService.RESTART"

        /** Intent action to perform a Syncthing stop. */
        const val ACTION_STOP = ".SyncthingService.STOP"

        /** Intent action to reset Syncthing's database. */
        const val ACTION_RESET_DATABASE = ".SyncthingService.RESET_DATABASE"

        /** Intent action to reset Syncthing's delta indexes. */
        const val ACTION_RESET_DELTAS = ".SyncthingService.RESET_DELTAS"

        const val ACTION_REFRESH_NETWORK_INFO = ".SyncthingService.REFRESH_NETWORK_INFO"

        /** Intent action to permanently ignore a device connection request. */
        const val ACTION_IGNORE_DEVICE = ".SyncthingService.IGNORE_DEVICE"

        /** Intent action to permanently ignore a folder share request. */
        const val ACTION_IGNORE_FOLDER = ".SyncthingService.IGNORE_FOLDER"

        /** Intent action to override folder changes. */
        const val ACTION_OVERRIDE_CHANGES = ".SyncthingService.OVERRIDE_CHANGES"

        /** Intent action to revert local folder changes. */
        const val ACTION_REVERT_LOCAL_CHANGES = ".SyncthingService.REVERT_LOCAL_CHANGES"

        /** Extra used together with ACTION_IGNORE_DEVICE, ACTION_IGNORE_FOLDER. */
        const val EXTRA_NOTIFICATION_ID = ".SyncthingService.EXTRA_NOTIFICATION_ID"

        /** Extra used together with ACTION_IGNORE_DEVICE. */
        const val EXTRA_DEVICE_ID = ".SyncthingService.EXTRA_DEVICE_ID"

        /** Extra used together with ACTION_IGNORE_DEVICE. */
        const val EXTRA_DEVICE_ADDRESS = ".SyncthingService.EXTRA_DEVICE_ADDRESS"

        /** Extra used together with ACTION_IGNORE_DEVICE. */
        const val EXTRA_DEVICE_NAME = ".SyncthingService.EXTRA_DEVICE_NAME"

        /** Extra used together with ACTION_IGNORE_FOLDER. */
        const val EXTRA_FOLDER_ID = ".SyncthingService.EXTRA_FOLDER_ID"

        /** Extra used together with ACTION_IGNORE_FOLDER. */
        const val EXTRA_FOLDER_LABEL = ".SyncthingService.EXTRA_FOLDER_LABEL"

        /** Extra used together with ACTION_STOP. */
        const val EXTRA_STOP_AFTER_CRASHED_NATIVE = ".SyncthingService.EXTRA_STOP_AFTER_CRASHED_NATIVE"
    }

    /**
     * Outcome of [replaceHttpsCertificate] / [resetHttpsCertificate].
     */
    enum class HttpsCertReplaceResult {
        /** The new certificate was applied and Syncthing came back online with it. */
        SUCCESS,
        /** The files were written but Syncthing is not currently meant to run; applies on next start. */
        SUCCESS_PENDING_START,
        /** The change failed and the previous certificate was restored. */
        FAILED,
    }

    fun interface OnHttpsCertReplaceResultListener {
        fun onResult(result: HttpsCertReplaceResult, errorDetail: String?)
    }

    fun interface OnServiceStateChangeListener {
        fun onServiceStateChange(currentState: State)
    }

    /**
     * Indicates the current state of SyncthingService and of Syncthing itself.
     */
    enum class State {
        /**
         * Service is initializing, Syncthing was not started yet.
         */
        INIT,
        /**
         * Syncthing binary is starting.
         */
        STARTING,
        /**
         * Syncthing binary is running,
         * Rest API is available,
         * RestApi class read the config and is fully initialized.
         */
        ACTIVE,
        /**
         * Syncthing binary is shutting down.
         */
        DISABLED,
        /**
         * There is some problem that prevents Syncthing from running.
         */
        ERROR,
    }

    private var enableVerboseLog = false

    /**
     * Initialize the service with State.DISABLED as [RunConditionMonitor] will
     * send an update if we should run the binary after it got instantiated in
     * [onStartCommand].
     */
    var currentState: State = State.DISABLED
        private set

    private lateinit var configRouter: ConfigRouter
    private var config: ConfigXml? = null
    private var syncthingRunnableJob: Job? = null

    private var shutdownJob: Job? = null
    private var serial = 0L
    private var startedAt = 0L
    private var startup: Job? = null
    @Volatile private var maintenanceInProgress = false
    internal val maintenance get() = maintenanceInProgress || httpsCertManager.busy
    internal var webVisible = false
        set(value) {
            if (value && !field && !coreBusy) runConditionMonitor?.smart?.manual()
            field = value
        }
    internal val protectSession get() = webVisible || maintenance
    internal val stopping get() = shutdownJob?.isCompleted == false
    internal val coreBusy get() = currentState == State.STARTING || currentState == State.ACTIVE
    val reasonFlow = MutableStateFlow("")
    private var lastFeedback = -5000L
    internal fun feedback(text: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFeedback < 1500) return
        lastFeedback = now
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    internal fun reasonChanged(text: String) {
        reasonFlow.value = text
        if (runConditionMonitor?.smart != null) notificationHandler.updatePersistentNotification(this)
    }

    internal val smartReason: String? get() = runConditionMonitor?.smart?.let {
        if (currentState == State.DISABLED || currentState == State.ACTIVE) getString(it.reason) else null
    }

    /**
     * Main-thread-only guard: true while a kill by binary name is queued or running via
     * [shutdownMutex]. [launchStartupTask] defers while this is set, so a freshly spawned
     * binary can never race a name-based kill aimed at the previous instance.
     */
    private var binaryKillPending = false

    /**
     * Main-thread-only counter of consecutive startups that aborted because the WebUI
     * port stayed occupied after the stale-binary kill (see [onWebUiPortOccupied]).
     * Reset as soon as a startup passes the port check.
     */
    private var portBusyRetryCount = 0

    private val onServiceStateChangeListeners = HashSet<OnServiceStateChangeListener>()
    private val binder = SyncthingServiceBinder(this)

    /**
     * Scope for the web gui availability poll. Callbacks are delivered on the
     * main thread like the old Volley/PollWebGuiAvailableTask path did.
     */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Scope for the blocking binary kill/join and old-instance cleanup. Deliberately not
     * cancelled in [onDestroy] (unlike [serviceScope]): the native process must still be
     * stopped when the service is torn down, and a second [shutdownToState] call must not
     * abort an already running kill. Coroutines on it simply drain and are then collected.
     */
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var webGuiPollJob: Job? = null

    var api: RestApi? = null
        private set

    /**
     * Adds the "Syncthing Camera" folder to the RUNNING config right after the user
     * enabled the feature, so no restart is needed. While the core is not running,
     * ConfigXml.updateIfNeeded covers it at the next startup instead.
     */
    private val syncthingCameraPrefListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == Constants.PREF_ENABLE_SYNCTHING_CAMERA) {
                addSyncthingCameraFolderIfMissing()
            }
        }

    private var eventPoller: EventPoller? = null

    /** Forwarded changes that happened before the REST config became usable. */
    private val pendingSafRescans = LinkedHashSet<String>()

    private var runConditionMonitor: RunConditionMonitor? = null

    private var syncthingRunnable: SyncthingRunnable? = null

    lateinit var notificationHandler: NotificationHandler

    lateinit var preferences: SharedPreferences

    /**
     * Object that must be locked upon accessing [currentState]
     */
    private val stateLock = Any()

    /**
     * Stores the result of the last should run decision received by OnShouldRunChangedListener.
     */
    private var lastDeterminedShouldRun = false

    /**
     * True if the user granted the storage permission.
     */
    private var storagePermissionGranted = false

    private lateinit var configBackupManager: ConfigBackupManager
    private var importRecovery: Job? = null
    internal val unsafeImport get() = configBackupManager.unsafeImport

    private lateinit var httpsCertManager: HttpsCertManager

    /**
     * True if the last run condition decision told the service to (re)start the binary.
     */
    fun shouldRunAfterRestart(): Boolean {
        return lastDeterminedShouldRun
    }

    /**
     * Starts the native binary.
     */
    override fun onCreate() {
        super.onCreate()
        isRunning = true
        current = this
        val app = application as SyncthingApp
        notificationHandler = app.notificationHandler
        preferences = app.preferences
        enableVerboseLog = AppPrefs.getPrefVerboseLog(preferences)
        LogV("onCreate")
        // Note: handing app storage back from a previous root-mode session happens on the
        // shutdown executor inside [launchStartupTask] - running the recursive chown (and a
        // possible first su spawn with an authorization dialog) here on the main thread
        // would block startup and risk ANR.
        configRouter = ConfigRouter(this)
        configBackupManager = ConfigBackupManager(this, preferences, enableVerboseLog)
        httpsCertManager = HttpsCertManager(this, serviceScope)

        // If runtime permissions are revoked, android kills and restarts the service.
        // We need to recheck if we still have the storage permission.
        storagePermissionGranted = PermissionUtil.haveStoragePermission(this)

        notificationHandler.setAppShutdownInProgress(false)

        // Nudge the core to rescan a forwarded folder whenever the bridge wrote
        // changes into it (the core cannot see SAF/provider-side changes itself).
        // api is resolved lazily because it may not exist yet at onCreate time. Keep a pending
        // set so the initial bridge reconcile cannot lose its nudge before config load.
        app.safBridge.onForwardedDirChanged = { folderPath ->
            val generation = app.safBridge.callbackGeneration(folderPath)
            serviceScope.launch {
                if (generation == null || app.safBridge.callbackGeneration(folderPath) != generation) return@launch
                requestSafCoreRescan(folderPath)
                runConditionMonitor?.smart?.forwarded(folderPath)
            }
        }
        // Install the callback before starting bridges. The first reconcile is immediate and
        // may finish before the REST API exists.
        if (configBackupManager.pendingImport) {
            // Do not expose a partially installed mapping to either side of a bridge.
            // The old process may have exited between any two database/file renames.
            maintenanceInProgress = true
            importRecovery = serviceScope.launch {
                val recovered = withContext(Dispatchers.IO) { configBackupManager.recoverInterruptedImport() }
                if (current !== this@SyncthingService) return@launch
                if (recovered) {
                    app.safBridge.resumeAfterConfigImport(false)
                    maintenanceInProgress = false
                    startSafMonitoring()
                } else {
                    onServiceStateChange(State.ERROR)
                    feedback(getString(R.string.saf_import_unsafe))
                }
            }
        } else startSafMonitoring()
        preferences.registerOnSharedPreferenceChangeListener(syncthingCameraPrefListener)
    }

    private fun startSafMonitoring() {
        if (maintenanceInProgress || JobUtils.runtime(this).getBoolean(JobUtils.EXIT, false)) return
        val bridge = (application as SyncthingApp).safBridge
        bridge.setSmartSleeping(SmartPreferences.read(preferences).enabled)
        bridge.startAll()
    }

    /**
     * Handles intent actions, e.g. [ACTION_RESTART]
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand")
        val recovery = importRecovery
        if (recovery?.isActive == true) {
            notificationHandler.updatePersistentNotification(this)
            serviceScope.launch {
                recovery.join()
                if (current === this@SyncthingService) onStartCommand(intent, flags, startId)
            }
            return START_STICKY
        }
        if (!configBackupManager.safeToResume) {
            notificationHandler.updatePersistentNotification(this)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val runtime = JobUtils.runtime(this)
        val staleJob = intent?.action == ACTION_JOB &&
            intent.getLongExtra(JobUtils.TOKEN, -1) != runtime.getLong(JobUtils.TOKEN, 0)
        val exited = runtime.getBoolean(JobUtils.EXIT, false)
        if (staleJob || exited) {
            if (!exited && runConditionMonitor != null) return START_STICKY
            notificationHandler.updatePersistentNotification(this)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        storagePermissionGranted = PermissionUtil.haveStoragePermission(this)
        if (!storagePermissionGranted) {
            Log.e(TAG, "User revoked storage permission. Stopping service.")
            // The service may have been started with startForegroundService(); the notification
            // helper starts it in the foreground before it stops, otherwise the system treats
            // the immediate stop as a foreground-service crash.
            notificationHandler.showStoragePermissionRevokedNotification(this)
            stopSelf()
            return START_NOT_STICKY
        }

        // Run condition monitor is enabled. Instantiate it on first onStartCommand
        // and enable callback on run condition change affecting the final decision
        // to run/terminate syncthing. After initial run conditions are collected
        // the first decision is sent to [onShouldRunDecisionChanged].
        val newMonitor = runConditionMonitor == null
        if (newMonitor) startSafMonitoring()
        if (newMonitor && (intent?.action == ACTION_SYNC_ONCE || intent?.action == ACTION_JOB) &&
            !Constants.getConfigFile(this).exists()) {
            notificationHandler.updatePersistentNotification(this)
            feedback(getString(R.string.config_file_missing))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (runConditionMonitor == null) {
            // Kotlin cannot SAM-convert method references to plain interfaces;
            // use object expressions (phase4 decision).
            runConditionMonitor = RunConditionMonitor(
                this,
                object : RunConditionMonitor.OnShouldRunChangedListener {
                    override fun onShouldRunDecisionChanged(shouldRun: Boolean) {
                        this@SyncthingService.onShouldRunDecisionChanged(shouldRun)
                    }
                },
                object : RunConditionMonitor.OnSyncPreconditionChangedListener {
                    override fun onSyncPreconditionChanged(runConditionMonitor: RunConditionMonitor) {
                        this@SyncthingService.applyCustomRunConditions(runConditionMonitor)
                    }
                }
            )
        }
        notificationHandler.updatePersistentNotification(this)

        if (intent?.action == ACTION_SYNC_ONCE || runtime.getBoolean(JobUtils.ONCE, false)) {
            runtime.edit().remove(JobUtils.ONCE).apply()
            runConditionMonitor?.requestOnce()
            if (intent?.action == ACTION_SYNC_ONCE) return START_STICKY
        }
        if (intent?.action == ACTION_JOB) {
            if (!newMonitor) runConditionMonitor?.jobFired()
            return START_STICKY
        }
        if (intent == null) {
            return START_STICKY
        }

        if (ACTION_RESTART == intent.action) {
            when (currentState) {
                State.ACTIVE -> shutdownToState(State.INIT) {
                    launchStartupTask(SyncthingRunnable.Command.main)
                }
                State.STARTING -> {
                    // A core is still launching (with the previous settings, e.g. the
                    // privilege mode). Restarting it now would kill it mid-startup, and
                    // silently dropping the request would leave the running core
                    // diverged from the preference - defer until the startup settled.
                    Log.w(TAG, "Restart requested in state $currentState, deferring ...")
                    scheduleRestartRetry()
                }
                else -> Log.i(TAG,
                        "Restart requested in state $currentState - core is not running, " +
                        "the next start picks up the new settings")
            }
        } else if (ACTION_STOP == intent.action) {
            if (intent.getBooleanExtra(EXTRA_STOP_AFTER_CRASHED_NATIVE, false)) {
                // We were requested to stop the service because the syncthing native
                // binary crashed. Changing currentState prevents the "defer until
                // syncthing is started" routine we normally use for clean shutdown
                // to take place. Instead, we will immediately shutdown the crashed
                // instance forcefully.
                currentState = State.ERROR
                shutdownToState(State.DISABLED) {
                    httpsCertManager.verifyDeferredCertificate(State.ERROR)
                }
            } else {
                // Graceful shutdown.
                if (currentState == State.STARTING ||
                    currentState == State.ACTIVE
                ) {
                    shutdownToState(State.DISABLED)
                }
            }
        } else if (ACTION_RESET_DATABASE == intent.action) {
            // 1. Stop syncthing native if it's running.
            // 2. Reset the database, syncthing native will exit after performing the reset.
            // 3. Relaunch syncthing native if it was previously running.
            if (!acquireMaintenance { maintenanceInProgress = true }) {
                Log.w(TAG, "Database reset blocked by another maintenance operation")
                return START_STICKY
            }
            Log.i(TAG, "Invoking reset of database")
            val resetDatabaseAndRestart = {
                serviceScope.launch {
                    try {
                        runBinaryWorkSerialized(shutdownMutex) {
                            SyncthingRunnable(this@SyncthingService, SyncthingRunnable.Command.resetdatabase)
                                .run(returnStdOut = false)
                        }
                    } finally {
                        maintenanceInProgress = false
                        evaluateRunConditions()
                    }
                    if (lastDeterminedShouldRun) {
                        launchStartupTask(SyncthingRunnable.Command.main)
                    }
                }
            }
            if (currentState != State.DISABLED) {
                // Shutdown the running binary first; its kill/join runs on the shutdown
                // executor and we continue once it has fully exited.
                shutdownToState(State.DISABLED) { resetDatabaseAndRestart() }
            } else {
                resetDatabaseAndRestart()
            }
        } else if (ACTION_RESET_DELTAS == intent.action) {
            // 1. Stop syncthing native if it's running.
            // 2. Reset delta index, syncthing native will NOT exit after performing the reset.
            // 3. If syncthing was previously NOT running: schedule a shutdown of the native
            //    binary after it left State.STARTING (to State.ACTIVE) - the moment when the
            //    reset delta index work was completed and Web UI came up. The shutdown gets
            //    deferred until State.ACTIVE was reached, then syncthing native will be
            //    shutdown synchronously.
            Log.i(TAG, "Invoking reset of delta indexes")
            val launchResetDeltasAndMaybeStop = {
                launchStartupTask(SyncthingRunnable.Command.resetdeltas)
                if (!lastDeterminedShouldRun) {
                    // Shutdown if syncthing was not running before the UI action was raised.
                    shutdownToState(State.DISABLED)
                }
            }
            if (currentState != State.DISABLED) {
                shutdownToState(State.DISABLED) { launchResetDeltasAndMaybeStop() }
            } else {
                launchResetDeltasAndMaybeStop()
            }
        } else if (ACTION_REFRESH_NETWORK_INFO == intent.action) {
            runConditionMonitor?.updateShouldRunDecision()
        } else if (ACTION_IGNORE_DEVICE == intent.action) {
            configRouter.ignoreDevice(
                api,
                intent.getStringExtra(EXTRA_DEVICE_ID),
                intent.getStringExtra(EXTRA_DEVICE_NAME),
                intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
            )
            notificationHandler.cancelConsentNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))
        } else if (ACTION_IGNORE_FOLDER == intent.action) {
            configRouter.ignoreFolder(
                api,
                intent.getStringExtra(EXTRA_DEVICE_ID),
                intent.getStringExtra(EXTRA_FOLDER_ID),
                intent.getStringExtra(EXTRA_FOLDER_LABEL)
            )
            notificationHandler.cancelConsentNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))
        } else if (ACTION_OVERRIDE_CHANGES == intent.action && currentState == State.ACTIVE) {
            intent.getStringExtra(EXTRA_FOLDER_ID)?.let { api?.overrideChanges(it) }
        } else if (ACTION_REVERT_LOCAL_CHANGES == intent.action && currentState == State.ACTIVE) {
            intent.getStringExtra(EXTRA_FOLDER_ID)?.let { api?.revertLocalChanges(it) }
        } else {
            afterFreshServiceInstanceStart()
        }
        return START_STICKY
    }

    /**
     * Event handler to catch a fresh service startup right after the run condition
     * evaluation took place and SyncthingNative may be starting in the background
     * meanwhilst or non-present.
     */
    private fun afterFreshServiceInstanceStart() {
        LogV("afterFreshServiceInstanceStart: Service started from scratch, SyncthingNative is going to STATE_$currentState meanwhilst ...")
        if (!stopping && currentState == State.DISABLED && runConditionMonitor?.smart == null) {
            // Read and parse the config from disk.
            val configXml = ConfigXml(this)
            try {
                configXml.loadConfig()
            } catch (e: ConfigXml.OpenConfigException) {
                notificationHandler.showCrashedNotification(R.string.config_read_failed, "afterFreshServiceInstanceStart:OpenConfigException")
                synchronized(stateLock) {
                    onServiceStateChange(State.ERROR)
                }
                stopSelf()
                return
            }
        }
    }

    /**
     * After run conditions monitored by [RunConditionMonitor] changed and
     * it had an influence on the decision to run/terminate syncthing, this
     * function is called to notify this class to run/terminate the syncthing binary.
     * [onServiceStateChange] is called while applying the decision change.
     */
    private fun onShouldRunDecisionChanged(newShouldRunDecision: Boolean) {
        if (newShouldRunDecision != lastDeterminedShouldRun) {
            Log.i(TAG, "shouldRun decision changed to $newShouldRunDecision according to configured run conditions.")
            lastDeterminedShouldRun = newShouldRunDecision

            // React to the shouldRun condition change.
            if (newShouldRunDecision) {
                // Start syncthing.
                when (currentState) {
                    State.DISABLED, State.INIT ->
                        launchStartupTask(SyncthingRunnable.Command.main)
                    State.STARTING, State.ACTIVE, State.ERROR -> {}
                }
            } else {
                // Stop syncthing.
                if (currentState == State.DISABLED) {
                    return
                }
                shutdownToState(State.DISABLED, allowStarting = true)
            }
        }
    }

    /**
     * After sync preconditions changed, we need to inform [RestApi] to pause or
     * unpause devices and folders as defined in per-object sync preferences.
     */
    private fun applyCustomRunConditions(runConditionMonitor: RunConditionMonitor) {
        synchronized(stateLock) {
            if (api != null && currentState == State.ACTIVE) {
                // Forward event because syncthing is running.
                api?.applyCustomRunConditions(runConditionMonitor)
                return
            }
        }

        // Cold starts apply custom pauses on IO while loading the launch config.
    }

    /**
     * Prepares to launch the syncthing binary.
     */
    fun launchStartupTask(srCommand: SyncthingRunnable.Command) {
        if (JobUtils.runtime(this).getBoolean(JobUtils.EXIT, false)) return
        if (current !== this || coreBusy || currentState == State.ERROR || maintenanceInProgress ||
            !configBackupManager.safeToResume) return
        if (srCommand == SyncthingRunnable.Command.main && !lastDeterminedShouldRun) return
        if (binaryKillPending || stopping) {
            val token = serial
            serviceScope.launch {
                shutdownJob?.join()
                if (binaryKillPending) delay(SHUTDOWN_RETRY_DELAY_MS)
                if (token == serial) launchStartupTask(srCommand)
            }
            return
        }
        val token = ++serial
        onServiceStateChange(State.STARTING)
        startup = serviceScope.launch(Dispatchers.Main) {
            // Initial decision can be issued from inside the monitor's constructor.
            val monitor = runConditionMonitor
            val loaded = try {
                runBinaryWorkSerialized(shutdownMutex) {
                    if (RootAccess.appStorageOwnedByRoot(this@SyncthingService)) {
                        check(RootAccess.handBackStorage(this@SyncthingService))
                    }
                    if (monitor != null) ConditionalPauses.applyDisk(this@SyncthingService, monitor)
                    else ConfigXml(this@SyncthingService).also { it.loadConfig() }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (token == serial) startupFailed()
                return@launch
            }
            if (token != serial || currentState != State.STARTING) return@launch
            startPrepared(srCommand, loaded, token)
        }
    }

    private fun startupFailed() {
        val smart = runConditionMonitor?.smart
        if (smart?.active == true) smart.finish(SmartPolicy.Result.FAILED)
        else {
            notificationHandler.showCrashedNotification(R.string.config_read_failed, "startup")
            onServiceStateChange(State.ERROR)
            stopSelf()
        }
    }

    private fun startPrepared(srCommand: SyncthingRunnable.Command, config: ConfigXml, token: Long) {
        this.config = config
        if (api == null) {
            api = RestApi(
                this, config.webGuiUrl, config.apiKey,
                { if (serial == token) onApiAvailable() },
                { if (serial == token) onServiceStateChange(currentState) },
                runAsRoot = AppPrefs.getLastCoreRunAsRoot(preferences),
                onConfirmedLocalDiscoveryChanged = { enabled ->
                    if (serial == token) syncthingRunnable?.updateLocalDiscovery(enabled)
                },
            )
            api?.smartMonitoring = runConditionMonitor?.smart?.active == true
        }

        // Check syncthingRunnable lifecycle and create singleton.
        if (syncthingRunnable != null || syncthingRunnableJob != null) {
            Log.e(TAG, "onStartupTaskCompleteListener: Syncthing binary lifecycle violated")
            return
        }
        val localDiscovery = runCatching { config.getOptions().localAnnounceEnabled }.getOrDefault(true)
        val runnable = SyncthingRunnable(this, srCommand, localDiscovery)
        runnable.onCoreExit = { restart ->
            serviceScope.launch {
                if (serial == token && syncthingRunnable === runnable && !runnable.plannedShutdown) {
                    if (restart) shutdownToState(State.INIT, allowStarting = true) {
                        launchStartupTask(SyncthingRunnable.Command.main)
                    } else {
                        val smart = runConditionMonitor?.smart
                        if (smart?.active == true) smart.finish(SmartPolicy.Result.FAILED)
                        else shutdownToState(State.DISABLED, allowStarting = true) {
                            httpsCertManager.verifyDeferredCertificate(State.ERROR)
                        }
                    }
                }
            }
        }
        syncthingRunnable = runnable

        // End any still-running old instance (eg left over from an in-place app upgrade)
        // on the shutdown mutex, then spawn the new binary from the main thread. The
        // cleanup kills by process name, so spawning must wait for it to complete.
        binaryKillPending = true
        shutdownScope.launch {
            val portOccupied = try {
                runBinaryWorkSerialized(shutdownMutex) {
                    killStaleBinary()
                    // A surviving root core may not be visible to ps. Never spawn over a live port.
                    Util.isTcpPortListening(config.webGuiBindPort)
                }
            } catch (_: Exception) {
                if (serial == token) startupFailed()
                return@launch
            } finally {
                if (serial == token) binaryKillPending = false
            }
            if (token != serial || syncthingRunnable !== runnable) {
                // shutdownToState ran while the cleanup was in flight and consumed the
                // pending runnable - the startup was aborted, do not spawn.
                Log.i(TAG, "launchStartupTask: Startup aborted, binary was shut down in the meantime.")
                return@launch
            }
            if (portOccupied) {
                onWebUiPortOccupied(config.webGuiBindPort)
                return@launch
            }
            portBusyRetryCount = 0
            if (runnable.plannedShutdown || current !== this@SyncthingService ||
                JobUtils.runtime(this@SyncthingService).getBoolean(JobUtils.EXIT, false)) return@launch
            startBinary(runnable, config)
        }
    }

    /**
     * The WebUI port is still bound after the stale-binary kill - most likely a root-uid
     * core that survived an app force-stop and that neither ps-based matching nor the
     * port-owner kill could stop. Spawning now would just exit with code 1.
     *
     * Self-heals through the normal shutdown-to-INIT cycle: its prepareShutdown runs
     * RestApi.shutdown, which POSTs system/shutdown to whatever is listening on the
     * WebUI port - with the same config and API key as the stale core, so the stale core
     * exits gracefully. Then the startup is retried; after [MAX_PORT_BUSY_RETRIES]
     * failed retries the service gives up with State.ERROR.
     */
    private fun onWebUiPortOccupied(port: Int) {
        Log.e(TAG, "launchStartupTask: WebUI tcp port $port still occupied after stale kill " +
                "(stale root core?). Retry $portBusyRetryCount/$MAX_PORT_BUSY_RETRIES")
        notificationHandler.showCrashedNotification(R.string.webui_tcp_port_unavailable, port.toString())
        if (portBusyRetryCount >= MAX_PORT_BUSY_RETRIES) {
            if (runConditionMonitor?.smart?.active == true) {
                startupFailed()
                return
            }
            synchronized(stateLock) {
                onServiceStateChange(State.ERROR)
            }
            stopSelf()
            return
        }
        portBusyRetryCount++
        shutdownToState(State.INIT) {
            launchStartupTask(SyncthingRunnable.Command.main)
        }
    }

    /**
     * Retries a deferred [ACTION_RESTART] (requested while State.STARTING) until the
     * startup settled. Bounded by [MAX_RESTART_RETRIES]: a startup that never reaches
     * ACTIVE must not queue retries forever. If the startup aborted (ERROR/DISABLED)
     * or the service was destroyed, the core is no longer running and the next natural
     * start picks up the new settings - the retry is dropped.
     */
    private fun scheduleRestartRetry(attempt: Int = 0, token: Long = serial) {
        if (attempt >= MAX_RESTART_RETRIES) {
            Log.w(TAG, "scheduleRestartRetry: Giving up after $attempt retries in state $currentState")
            return
        }
        serviceScope.launch {
            delay(SHUTDOWN_RETRY_DELAY_MS)
            if (token != serial) return@launch
            when (currentState) {
                State.ACTIVE -> shutdownToState(State.INIT) {
                    launchStartupTask(SyncthingRunnable.Command.main)
                }
                State.STARTING -> scheduleRestartRetry(attempt + 1)
                else -> Log.i(TAG,
                        "Deferred restart aborted in state $currentState - core is not running")
            }
        }
    }

    private fun startBinary(runnable: SyncthingRunnable, config: ConfigXml) {
        // Run the syncthing binary on the IO dispatcher. shutdownScope (not serviceScope):
        // the job must survive serviceScope.cancel() in onDestroy so the shutdown path can
        // still join it after killing the process.
        startedAt = SystemClock.elapsedRealtime()
        Log.i("SmartSync", "start gen=${runConditionMonitor?.smart?.generation ?: 0}")
        syncthingRunnableJob = shutdownScope.launch(Dispatchers.IO) {
            try {
                runnable.execute(returnStdOut = false)
            } catch (e: SyncthingRunnable.ExecutableNotFoundException) {
                Log.e(TAG, "syncthingRunnable: Uncaught exception [ExecutableNotFoundException]", e)
                withContext(Dispatchers.Main.immediate) {
                    if (syncthingRunnable === runnable) startupFailed()
                    notificationHandler.showCrashedNotification(
                        R.string.executable_not_found,
                        Constants.FILENAME_SYNCTHING_BINARY
                    )
                }
            }
        }

        // Wait for the web-gui of the native syncthing binary to come online.
        //
        // In case the binary is to be stopped, also be aware that another thread could request
        // to stop the binary in the time while waiting for the GUI to become active. See the
        // comment for [onDestroy] for details.
        if (webGuiPollJob == null) {
            // Poll for the web-gui of the native syncthing binary to come online.
            //
            // In case the binary is to be stopped, also be aware that another thread could request
            // to stop the binary in the time while waiting for the GUI to become active. See the
            // comment for [onDestroy] for details.
            val pollClient = ApiClient(
                httpsCertFile = Constants.getHttpsCertFile(this),
                url = config.webGuiUrl,
                apiKey = config.apiKey,
                logFailures = false,
            )
            webGuiPollJob = serviceScope.launch {
                pollWebGuiUntilAvailable(
                    fetch = { pollClient.get("") },
                    webGuiUrl = config.webGuiUrl.toString(),
                    onAvailable = { if (syncthingRunnable === runnable) api?.readConfigFromRestApi() },
                )
            }
        }
    }

    /**
     * Called when [RestApi.checkReadConfigFromRestApiCompleted] detects
     * the RestApi class has been fully initialized.
     * UI stressing results in api getting null on simultaneous shutdown, so
     * we check it for safety.
     */
    private fun onApiAvailable() {
        val restApi = api
        if (restApi == null) {
            Log.e(TAG, "onApiAvailable: Did we stop the binary during startup? api == null")
            return
        }
        synchronized(stateLock) {
            if (currentState != State.STARTING) {
                Log.e(TAG, "onApiAvailable: Wrong state $currentState detected. Cancelling callback.")
                return
            }
            onServiceStateChange(State.ACTIVE)
        }

        Log.i("SmartSync", "ready ms=${SystemClock.elapsedRealtime() - startedAt}")
        runConditionMonitor?.smart?.ready(restApi)
        runConditionMonitor?.let { restApi.applyCustomRunConditions(it) }
        if (eventPoller == null) {
            eventPoller = EventPoller(this, restApi).also { it.start() }
        }

        val pending = synchronized(pendingSafRescans) {
            val paths = pendingSafRescans.toList()
            pendingSafRescans.clear()
            paths
        }
        pending.forEach { restApi.rescanFolderByPath(it) }

        // Close the "enabled while STARTING" gap: ConfigXml already ran before the
        // pref was flipped, so make sure the camera folder exists once the API is up.
        addSyncthingCameraFolderIfMissing()
    }

    private fun addSyncthingCameraFolderIfMissing() {
        if (!preferences.getBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false)) {
            return
        }
        val restApi = api ?: return
        if (!restApi.isConfigLoaded) {
            return
        }
        if (restApi.folders.any { it.id == Constants.syncthingCameraFolderId }) {
            return
        }
        val folder = buildSyncthingCameraFolder(this)
        if (folder == null) {
            Log.e(TAG, "addSyncthingCameraFolderIfMissing: Could not determine the camera storage dir")
            return
        }
        Log.i(TAG, "addSyncthingCameraFolderIfMissing: Adding camera folder to the running config")
        restApi.addFolder(folder)
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    /**
     * Stops the native binary.
     * Shuts down RunConditionMonitor instance.
     */
    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        if (current === this) current = null
        isRunning = false
        preferences.unregisterOnSharedPreferenceChangeListener(syncthingCameraPrefListener)
        val safBridge = (application as SyncthingApp).safBridge
        safBridge.onForwardedDirChanged = null
        safBridge.stopAll()
        synchronized(pendingSafRescans) { pendingSafRescans.clear() }
        if (runConditionMonitor != null) {
            // Shut down the OnShouldRunChangedListener so we won't get interrupted by run
            // condition events that occur during shutdown.
            runConditionMonitor?.shutdown()
        }
        notificationHandler.setAppShutdownInProgress(true)
        if (!storagePermissionGranted) {
            // If the storage permission got revoked, we did not start the binary and
            // are in State.INIT requiring an immediate shutdown of this service class.
            Log.i(TAG, "Shutting down syncthing binary due to missing storage permission.")
        }
        shutdownToState(State.DISABLED, allowStarting = true)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun requestSafCoreRescan(folderPath: String) {
        val readyApi: RestApi?
        synchronized(pendingSafRescans) {
            val currentApi = api
            if (currentApi == null || !currentApi.isConfigLoaded) {
                pendingSafRescans.add(folderPath)
                return
            }
            readyApi = currentApi
        }
        readyApi?.rescanFolderByPath(folderPath)
    }

    internal fun pauseSafBridgesForConfigImport(): Boolean {
        return (application as SyncthingApp).safBridge.pauseForConfigImport()
    }

    internal fun resumeSafBridgesAfterConfigImport(wasStarted: Boolean) {
        val app = application as SyncthingApp
        app.safBridge.setSmartSleeping(SmartPreferences.read(app.preferences).enabled)
        app.safBridge.resumeAfterConfigImport(wasStarted)
    }

    /**
     * Stop SyncthingNative and all helpers like event processor and api handler.
     * Sets [currentState] to newState.
     *
     * The blocking kill/join of the native binary runs on [shutdownMutex] + IO: the
     * calling (main) thread returns immediately and [onShutdownComplete] is invoked on
     * the main thread once the binary has fully exited. Must be called from the main
     * thread.
     */
    fun shutdownToState(newState: State, allowStarting: Boolean = false, onShutdownComplete: (() -> Unit)? = null) {
        val existing = shutdownJob
        if (existing != null && !existing.isCompleted) {
            shutdownScope.launch {
                existing.join()
                if (currentState != State.ERROR) onShutdownComplete?.invoke()
            }
            return
        }
        val previous = serial
        if (currentState == State.STARTING && !allowStarting) {
            shutdownScope.launch {
                withTimeoutOrNull(30_000L) {
                    while (serial == previous && currentState == State.STARTING) delay(SHUTDOWN_RETRY_DELAY_MS)
                }
                if (serial == previous) shutdownToState(newState, true, onShutdownComplete)
            }
            return
        }
        val token = ++serial
        startup?.cancel()
        val runnable = syncthingRunnable
        val runnableJob = syncthingRunnableJob
        val retiring = api
        runnable?.markPlannedShutdown()
        prepareShutdown(newState)
        syncthingRunnable = null
        syncthingRunnableJob = null
        if (runnable == null && !binaryKillPending && startup == null) {
            onShutdownComplete?.let { complete ->
                shutdownScope.launch(Dispatchers.Main) { if (serial == token) complete() }
            }
            return
        }
        val starting = startup
        startup = null
        binaryKillPending = true
        shutdownJob = shutdownScope.launch {
            val exited = try {
                starting?.join()
                runBinaryWorkSerialized(shutdownMutex) {
                    retiring?.awaitShutdown()
                    if (runnable != null) killBinaryAndAwaitExit(runnable, runnableJob)
                    if (AppPrefs.getLastCoreRunAsRoot(preferences) && RootAccess.appStorageOwnedByRoot(this@SyncthingService))
                        RootAccess.handBackStorage(this@SyncthingService)
                    true
                }
            } catch (_: Exception) {
                Log.e(TAG, "Could not verify native exit")
                false
            } finally {
                binaryKillPending = false
            }
            if (serial != token || current !== this@SyncthingService) return@launch
            if (!exited) {
                onServiceStateChange(State.ERROR)
                runnableJob?.invokeOnCompletion {
                    serviceScope.launch {
                        if (serial == token) {
                            onServiceStateChange(State.DISABLED)
                            runConditionMonitor?.tick()
                        }
                    }
                }
                return@launch
            }
            if (newState == State.DISABLED && SmartPreferences.read(preferences).enabled)
                (application as SyncthingApp).safBridge.setSmartSleeping(true)
            onShutdownComplete?.invoke()
            serviceScope.launch(Dispatchers.Main) { runConditionMonitor?.tick() }
        }
    }

    /** Backup callers run on IO. Always wait for the same serialized stop as the UI. */
    fun shutdownToStateBlocking(newState: State) = runBlocking {
        val done = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) {
            shutdownToState(newState, allowStarting = true) { done.complete(Unit) }
        }
        check(withTimeoutOrNull(90_000L) { done.await(); true } == true)
    }

    private fun prepareShutdown(newState: State) {
        runConditionMonitor?.smart?.retired()
        synchronized(stateLock) {
            onServiceStateChange(newState)
        }

        webGuiPollJob?.cancel()
        webGuiPollJob = null

        eventPoller?.let {
            it.stop()
            eventPoller = null
        }

        notificationHandler.cancelRestartNotification()

        api?.let {
            if (syncthingRunnable != null) {
                it.shutdown()
            }
            api = null
        }
    }

    private suspend fun killBinaryAndAwaitExit(runnable: SyncthingRunnable, runnableJob: Job?) {
        // Mark BEFORE the kill so the runnable's exit watcher sees the flag as soon as
        // waitFor returns: a graceful shutdown exceeding the kill grace period gets
        // escalated to SIGKILL by our own killProcess, and the resulting exit 137 must
        // not be reported as a crash.
        runnable.markPlannedShutdown()
        if (runnableJob == null) return
        if (withTimeoutOrNull(5_000L) { runnableJob.join(); true } == true) return
        repeat(2) {
            killStaleBinary()
            if (withTimeoutOrNull(15_000L) { runnableJob.join(); true } == true) return
        }
        error("Native process did not exit")
    }

    /** A reclaimed root session may have left config.xml unreadable before preflight. */
    internal suspend fun recoverSmartStorage() {
        if (!AppPrefs.getLastCoreRunAsRoot(preferences) || !RootAccess.appStorageOwnedByRoot(this)) return
        runBinaryWorkSerialized(shutdownMutex) {
            killStaleBinary()
            check(RootAccess.handBackStorage(this@SyncthingService))
        }
    }

    /**
     * Ends stale instances of the syncthing binary, e.g. leftovers from an in-place app
     * upgrade or the currently running core during a forced shutdown.
     *
     * The privilege mode comes from the last-launch marker, not the user preference: right
     * after a toggle the running core still has the previous mode, and a root-uid core is
     * invisible to the app's own `ps` (kill EPERM). Root lookups use the FULL binary path —
     * other installed forks ship cores with the same basename, which a basename match
     * would kill as collateral.
     */
    private fun killStaleBinary() {
        val asRoot = AppPrefs.getLastCoreRunAsRoot(preferences)
        val processName = if (asRoot) {
            Constants.getSyncthingBinary(this).absolutePath
        } else {
            Constants.FILENAME_SYNCTHING_BINARY
        }
        Util.killProcess(processName, asRoot)
        // Last resort for a stale root-uid core that survived an app force-stop: the
        // ps-based kill above can come up empty (the shell may not see the root process
        // or may have fallen back to an unprivileged shell). Whoever still holds our
        // WebUI port is then almost certainly that stale core - kill it by port owner,
        // but only after verifying it is an instance of our own binary.
        val port = config?.webGuiBindPort
        if (asRoot && port != null && Util.isTcpPortListening(port)) {
            Log.w(TAG, "killStaleBinary: WebUI port $port still in use after ps-based kill, " +
                    "trying port-owner kill")
            Util.killPortListenerAsRoot(port, Constants.getSyncthingBinary(this).name)
        }
    }

    /**
     * Force re-evaluating run conditions immediately e.g. after
     * preferences were modified by SettingsActivity#onStop.
     */
    fun evaluateRunConditions() {
        if (runConditionMonitor == null) {
            return
        }
        Log.d(TAG, "Forced re-evaluating run conditions ...")
        runConditionMonitor?.updateShouldRunDecision()
    }

    /**
     * Register a listener for the syncthing API state changing.
     * The listener is called immediately with the current state, and again whenever the state
     * changes. The call is always from the GUI thread.
     *
     * @see unregisterOnServiceStateChangeListener
     */
    fun registerOnServiceStateChangeListener(listener: OnServiceStateChangeListener) {
        // Initially send the current state to the new subscriber to make sure it doesn't stay
        // in undefined state forever until the state next change occurs.
        listener.onServiceStateChange(currentState)
        onServiceStateChangeListeners.add(listener)
    }

    /**
     * Unregisters a previously registered listener.
     *
     * @see registerOnServiceStateChangeListener
     */
    fun unregisterOnServiceStateChangeListener(listener: OnServiceStateChangeListener) {
        onServiceStateChangeListeners.remove(listener)
    }

    /**
     * Called to notify listeners of an API change.
     */
    private fun onServiceStateChange(newState: State) {
        if (newState == currentState) {
            Log.d(TAG, "onServiceStateChange: Called with unchanged state $newState")
            return
        }
        Log.i(TAG, "onServiceStateChange: from $currentState to $newState")
        currentState = newState
        serviceScope.launch {
            notificationHandler.updatePersistentNotification(this@SyncthingService)
            val iterator = onServiceStateChangeListeners.iterator()
            while (iterator.hasNext()) {
                iterator.next().onServiceStateChange(currentState)
            }
        }
        serviceScope.launch(Dispatchers.Main) {
            if (currentState == newState) httpsCertManager.verifyDeferredCertificate(newState)
        }
    }

    val runDecisionExplanation: String
        get() {
            val monitor = runConditionMonitor
                ?: return resources.getString(R.string.reason_run_condition_monitor_not_instantiated)
            return monitor.getRunDecisionExplanation()
        }

    /**
     * Exports the local config and keys to [Constants.EXPORT_PATH].
     */
    fun exportConfig(): Boolean {
        return maintain(false) { configBackupManager.exportConfig() }
    }

    /**
     * Imports config and keys from [Constants.EXPORT_PATH].
     *
     * @return True if the import was successful, false otherwise (eg if files aren't found).
     */
    fun importConfig(): Boolean {
        // Do not replace certificate files while the pending certificate transaction owns them.
        if (httpsCertManager.hasPendingChange()) {
            Log.w(TAG, "Config import deferred until HTTPS certificate verification finishes")
            return false
        }
        return maintain(true) { configBackupManager.importConfig() }
    }

    /** Reserve the shared file set atomically across main-thread and IO callers. */
    internal fun acquireMaintenance(markBusy: () -> Unit): Boolean = synchronized(stateLock) {
        if (maintenance || !configBackupManager.safeToResume) return false
        markBusy()
        true
    }

    private fun maintain(importing: Boolean, action: () -> Boolean): Boolean {
        if (!acquireMaintenance { maintenanceInProgress = true }) return false
        var success = false
        return try {
            if (stopping) shutdownToStateBlocking(State.DISABLED)
            if (importing) runBlocking {
                withContext(Dispatchers.Main.immediate) { runConditionMonitor?.smart?.pauseForImport() }
            }
            action().also { success = it }
        } catch (e: Exception) {
            Log.w(TAG, "Maintenance interrupted kind=${e.javaClass.simpleName}")
            false
        } finally {
            serviceScope.launch {
                maintenanceInProgress = false
                if (!configBackupManager.safeToResume) {
                    onServiceStateChange(State.ERROR)
                    return@launch
                }
                if (importing && success) {
                    synchronized(pendingSafRescans) { pendingSafRescans.clear() }
                    runConditionMonitor?.imported()
                } else evaluateRunConditions()
                if (lastDeterminedShouldRun && !coreBusy)
                    launchStartupTask(SyncthingRunnable.Command.main)
            }
        }
    }

    fun replaceHttpsCertificate(
        certPem: ByteArray,
        keyPem: ByteArray,
        listener: OnHttpsCertReplaceResultListener
    ) {
        httpsCertManager.replaceHttpsCertificate(certPem, keyPem, listener)
    }

    fun resetHttpsCertificate(listener: OnHttpsCertReplaceResultListener) {
        httpsCertManager.resetHttpsCertificate(listener)
    }

    private fun LogV(logMessage: String) {
        if (enableVerboseLog) {
            Log.v(TAG, logMessage)
        }
    }
}

/**
 * Polls [fetch] every WEB_GUI_POLL_INTERVAL ms until one
 * attempt succeeds, then invokes [onAvailable] exactly once and returns.
 *
 * This replaces the former `PollWebGuiAvailableTask` (deleted in phase7): the poll loop is
 * inlined into the service, which is now Kotlin, but kept as a top-level function taking a
 * `fetch` lambda so the retry/cancel semantics stay unit-testable without a real service.
 *
 * Behaviour parity with the deleted implementation:
 *  - Transport failures (syncthing not up yet) retry silently: connection failures and
 *    timeouts log at most once every 10 attempts, everything else warns.
 *  - Cancelling the calling coroutine stops the poll and the in-flight request (ApiClient
 *    awaits the OkHttp call with coroutine-aware cancellation), like the old
 *    `cancelRequestsAndCallback` did.
 */
internal suspend fun pollWebGuiUntilAvailable(
    fetch: suspend () -> String,
    webGuiUrl: String,
    onAvailable: () -> Unit,
) {
    Log.i(TAG, "Starting to poll for web gui availability")
    var logIncidence = 0
    while (true) {
        try {
            fetch()
            Log.i(TAG, "Web GUI has come online at $webGuiUrl")
            onAvailable()
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (e is ConnectException || e is SocketTimeoutException) {
                logIncidence++
                if (logIncidence == 1 || logIncidence % 10 == 0) {
                    Log.v(TAG, "Polling web gui ... ($logIncidence)")
                }
            } else {
                Log.w(TAG, "Unexpected error while polling web gui", e)
            }
            delay(WEB_GUI_POLL_INTERVAL)
        }
    }
}
