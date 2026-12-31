package com.nutomic.syncthingandroid.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.util.ConfigXml
import com.nutomic.syncthingandroid.util.JobUtils
import com.nutomic.syncthingandroid.util.PermissionUtil
import com.nutomic.syncthingandroid.util.RootAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Main-thread adapter. Only RunConditionMonitor can publish the resulting run decision. */
internal class SmartSync(
    private val service: SyncthingService,
    private val monitor: RunConditionMonitor,
    settings: SmartPreferences,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val prefs = service.preferences
    private val store = JobUtils.runtime(service)
    private val boot = JobUtils.bootCount(service)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val bridge = (service.application as SyncthingApp).safBridge
    private val policy = SmartPolicy(settings, clock)
    private var timer: Job? = null
    private var alarm = Long.MAX_VALUE
    private var work: Job? = null
    private var epoch = 0L
    private var lastSaved: SmartPolicy.Saved? = null
    private var readyApi: RestApi? = null
    private var launching = false
    private var canLaunch = false
    private var unavailable = false
    private var emptyUntil = 0L
    private var previousLegal = false
    private var ending = false
    private var preparingSince = 0L
    private var apiReadyAt = 0L
    private var scanTimed = false
    private val milestones = mutableSetOf<String>()
    private fun mark(name: String) {
        if (name == "final" || milestones.add(name)) Log.i("SmartSync", "milestone name=$name ms=${clock() - apiReadyAt}")
    }
    private var folderList = emptyList<Folder>()
    private var scopeLoaded = false
    private var rootDenied = store.getBoolean("rootDenied", false)
    private var preparedWithFailures = false
    private var scanJob: Job? = null
    private val overlap = ScanRanges()
    private val watcher = SmartFolders(scope, listOf(service.cacheDir, service.codeCacheDir)) { dirty ->
        if (launching || canLaunch) {
            dirty.forEach { (id, subs) -> subs.forEach { overlap.add(id, it.orEmpty()) } }
            readyApi?.let { scanOverlap(it) }
        }
        change()
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_BATTERY_CHANGED) {
                watcher.clear()
                arm()
                change()
            } else {
                // Registration can deliver the sticky intent synchronously inside this constructor.
                scope.launch { monitor.updateShouldRunDecision() }
            }
        }
    }
    val once get() = policy.once
    val active get() = policy.requested
    val generation get() = policy.generation
    val phase get() = policy.phase
    var reason = R.string.smart_sleeping
        private set

    init {
        if (settings.enabled && boot >= 0 && store.getInt("boot", -2) == boot) {
            policy.restore(SmartPolicy.Saved(store.getBoolean("pending", true),
                store.getLong("checked", -1), store.getLong("retry", 0),
                store.getInt("failures", 0), store.getString("starts", "")!!.split(',').mapNotNull { it.toLongOrNull() },
                store.getBoolean("partial", false), store.getBoolean("fresh", false),
                runCatching { Json.decodeFromString<Map<String, SmartPolicy.Retry>>(
                    store.getString("targets", "{}") ?: "{}") }.getOrDefault(emptyMap())))
        }
        ContextCompat.registerReceiver(service, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        if (settings.enabled) {
            ContextCompat.registerReceiver(service, receiver, IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addDataScheme("file")
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun save() {
        if (!policy.settings.enabled) return
        val value = policy.save()
        if (value == lastSaved) return
        lastSaved = value
        store.edit().putInt("boot", boot).putBoolean("pending", value.pending)
            .putLong("checked", value.checked).putLong("retry", value.retry)
            .putBoolean("partial", value.partial).putBoolean("fresh", value.changed)
            .putString("targets", Json.encodeToString(value.targets))
            .putInt("failures", value.failures).putString("starts", value.starts.joinToString(",")).apply()
    }

    fun resetRoot() {
        rootDenied = false
        store.edit().remove("rootDenied").apply()
        change()
    }

    fun change() {
        policy.change()
        save()
        monitor.tick()
    }

    fun configChanged() {
        if (service.coreBusy || service.maintenance || service.stopping) return
        epoch++
        work?.cancel()
        work = null
        launching = false
        unavailable = false
        policy.scopeChanged()
        emptyUntil = 0
        scopeLoaded = false
        watcher.clear()
        change()
    }

    /** Config replacement must not race a delayed scope read or an old idle confirmation. */
    suspend fun pauseForImport() {
        epoch++
        val pending = listOfNotNull(work, scanJob)
        work = null
        scanJob = null
        launching = false
        scopeLoaded = false
        timer?.cancel()
        watcher.clear()
        pending.forEach { it.cancel() }
        pending.forEach { it.join() }
    }

    fun retired() {
        if (readyApi == null && !active) return
        epoch++
        readyApi?.onSmartIndexed = null
        readyApi = null
        work?.cancel()
        work = null
        scanJob?.cancel()
        scanJob = null
        if (active) policy.start(cold = false)
    }

    fun manualAllowed() = batteryAllowed()
    fun forwarded(path: String) {
        if (active || folderList.any { it.path == path && it.fsWatcherEnabled }) change()
    }

    fun manual() {
        policy.manual()
        save()
    }

    private fun arm(): Job? {
        if (!policy.settings.enabled && !once) return null
        return watcher.watch(folderList.filter {
            it.fsWatcherEnabled && it.path.isNotBlank() && !bridge.isForwardedPath(it.path) &&
                it.type != Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED
        }.associate { it.id to it.path })
    }

    fun job() {
        alarm = Long.MAX_VALUE
        if (!active) scopeLoaded = false
        monitor.tick()
    }

    private fun schedule(at: Long, durable: Boolean = false) {
        timer?.cancel()
        val now = clock()
        if (at != Long.MAX_VALUE) {
            timer = scope.launch {
                delay((at - now).coerceAtLeast(1))
                monitor.tick()
            }
        }
        if (!policy.settings.enabled) return
        // A sliding debounce window uses one in-process timer. Do not reschedule a job per file.
        val deadline = if (durable) at else now + policy.settings.intervalMs
        if (alarm <= now || alarm == Long.MAX_VALUE || deadline < alarm - 1000 || durable && deadline > alarm + 60_000) {
            if (JobUtils.scheduleSmart(service, deadline)) alarm = deadline
        }
    }

    fun stop(clear: Boolean) {
        epoch++
        watcher.clear()
        scope.cancel()
        service.unregisterReceiver(receiver)
        (readyApi ?: service.api)?.let { it.onSmartActivity = null; it.onSmartIndexed = null; it.smartMonitoring = false }
        if (clear) {
            bridge.setSmartSleeping(false)
            store.edit().remove("boot").remove("starts").remove("partial").remove("fresh").remove("targets").remove("pending").remove("retry").apply()
        }
    }

    private fun batteryAllowed(): Boolean {
        val intent = service.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return policy.battery(intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1,
            intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1,
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
    }

    fun evaluate(settings: SmartPreferences, allowed: Boolean, force: Int, wifi: Boolean): Boolean {
        policy.settings = settings
        val forceStart = force == Constants.BTNSTATE_FORCE_START
        val forceStop = force == Constants.BTNSTATE_FORCE_STOP
        val battery = forceStart || batteryAllowed()
        val legal = allowed && battery && !forceStop && PermissionUtil.haveStoragePermission(service)
        if (!previousLegal && legal) {
            emptyUntil = 0
            unavailable = false
        }
        previousLegal = legal
        policy.environment(legal, settings.onWifi && wifi)
        save()
        if (!legal || forceStart) {
            if (active || once || launching) finish(if (forceStop) SmartPolicy.Result.CANCELLED else SmartPolicy.Result.BLOCKED)
            reason = when {
                forceStart -> R.string.reason_force_start
                forceStop -> R.string.reason_force_stop
                !battery -> R.string.smart_low_battery
                else -> R.string.smart_waiting
            }
            if (forceStart) {
                ending = false
                service.api?.smartMonitoring = false
                watcher.clear()
                bridge.setSmartSleeping(false)
            } else {
                if (!scopeLoaded && !service.coreBusy && !rootDenied) loadScope(false)
                if (!service.coreBusy) bridge.setSmartSleeping(true)
            }
            if (forceStop || forceStart) {
                timer?.cancel()
                if (settings.enabled && alarm != Long.MAX_VALUE) {
                    JobUtils.cancelAllScheduledJobs(service)
                    alarm = Long.MAX_VALUE
                }
            } else schedule(Long.MAX_VALUE)
            return forceStart
        }

        if (ending) {
            ending = false
            schedule(clock() + 1_000)
            return false
        }
        if (service.maintenance || service.stopping) {
            schedule(clock() + 5_000)
            return active && canLaunch
        }
        val now = clock()
        if (launching && now - preparingSince > SmartPolicy.START_TIMEOUT) {
            finish(SmartPolicy.Result.FAILED)
            return false
        }
        if (active) {
            reason = R.string.smart_running
            if (service.currentState == SyncthingService.State.ACTIVE && service.api != null && readyApi !== service.api)
                ready(service.api!!)
            if (policy.wakeAt <= now && (!service.protectSession || readyApi == null)) {
                if (readyApi == null) {
                    finish(SmartPolicy.Result.FAILED)
                    return false
                } else if (work == null) probe(readyApi!!)
            }
            if (active) {
                val next = if (policy.wakeAt > now) policy.wakeAt else now + SmartPolicy.WAIT_SAMPLE
                schedule(next, durable = policy.phase == SmartPolicy.Phase.VERIFY && policy.wakeAt > now)
                return canLaunch
            }
        }

        if (!settings.enabled && !once) return false
        val warm = service.coreBusy
        val due = if (once) policy.due() else maxOf(policy.due(), emptyUntil)
        if (!warm && now < due) {
            reason = when {
                unavailable -> R.string.smart_no_folders
                policy.phase == SmartPolicy.Phase.BACKOFF -> R.string.smart_incomplete
                else -> R.string.smart_sleeping
            }
            bridge.setSmartSleeping(true)
            if (!scopeLoaded && !rootDenied) loadScope(false)
            schedule(due, true)
            return false
        }
        if (warm) {
            policy.start(cold = false)
            canLaunch = true
            service.api?.smartMonitoring = true
            if (service.currentState == SyncthingService.State.ACTIVE) ready(service.api!!)
        } else if (work == null) loadScope(true)
        reason = R.string.smart_running
        schedule(if (active) policy.nextProbe else now + SmartPolicy.WAIT_SAMPLE)
        return warm
    }

    // Run configuration reads, stale-root recovery and provider reconciliation off-main.
    private fun loadScope(start: Boolean) {
        if (work != null || service.maintenance) return
        val token = epoch
        val root = AppPrefs.getRunAsRoot(prefs)
        val explicit = once
        if (start) {
            unavailable = false
            launching = true
            preparingSince = clock()
            overlap.drain()
        }
        work = scope.launch {
            try {
                val (folders, enabled) = withContext(Dispatchers.IO) {
                    if (root && rootDenied && !explicit) error("root authorization required")
                    if (start && root && !runCatching {
                            RootAccess.isSuAvailable() && RootAccess.suBinaryPath() != null
                        }.getOrDefault(false)) {
                        store.edit().putBoolean("rootDenied", true).apply()
                        error("root denied")
                    }
                    if (start) service.recoverSmartStorage()
                    val xml = ConfigXml(service)
                    xml.loadConfig()
                    val peers = xml.getDevices(false).filter {
                        !(monitor.pauseFor(Constants.PREF_OBJECT_PREFIX_DEVICE + it.deviceID, it.paused) ?: it.paused)
                    }.mapTo(hashSetOf()) { it.deviceID }
                    val enabled = xml.folders.filter { f ->
                        !(monitor.pauseFor(Constants.PREF_OBJECT_PREFIX_FOLDER + f.id, f.paused) ?: f.paused)
                    }
                    val shared = enabled.filter { f -> f.getSharedWithDevices().any { it.deviceID in peers } }
                    shared to enabled
                }
                if (token != epoch) return@launch
                folderList = folders
                scopeLoaded = true
                arm()
                if (start && (folders.isNotEmpty() || service.webVisible)) {
                    val ok = bridge.prepareSmartStart()
                    if (token != epoch) return@launch
                    preparedWithFailures = !ok
                    // The core can index an enabled folder even while all its peers are paused.
                    val failedMirrors = enabled.filter { bridge.isForwardedPath(it.path) && !bridge.smartReady(it.path) }
                    if (folders.isNotEmpty() && folders.all { it in failedMirrors } ||
                        failedMirrors.any { !bridge.safeWhileUnavailable(it.path, it.markerName) })
                        error("unsafe or unavailable mirror")
                    if (token != epoch) return@launch
                    if (root) {
                        rootDenied = false
                        store.edit().remove("rootDenied").apply()
                    }
                    policy.start(cold = true)
                    canLaunch = true
                    save()
                } else if (start) {
                    unavailable = true
                    emptyUntil = clock() + policy.settings.intervalMs
                    finish(SmartPolicy.Result.BLOCKED)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                Log.w("SmartSync", "preflight failed type=${failure.javaClass.simpleName}")
                rootDenied = store.getBoolean("rootDenied", false)
                scopeLoaded = true
                if (start) finish(SmartPolicy.Result.FAILED)
            } finally {
                if (token == epoch) {
                    work = null
                    launching = false
                    monitor.tick()
                }
            }
        }
    }

    private suspend fun watchCurrentFolders(api: RestApi) {
        if (!policy.settings.enabled && !once) return
        folderList = withContext(Dispatchers.IO) {
            val peers = api.getDevices(false).filterNot { it.paused }.mapTo(hashSetOf()) { it.deviceID }
            api.folders.filter { f -> !f.paused && f.getSharedWithDevices().any { it.deviceID in peers } }
        }
        arm()?.join()
    }

    fun ready(api: RestApi) {
        if (!active || api === readyApi) return
        readyApi = api
        api.smartMonitoring = true
        milestones.clear()
        api.onSmartIndexed = { id, filenames, scanStarted ->
            scope.launch {
                if (api === readyApi && overlap.isNotEmpty) {
                    overlap.indexed(id, filenames.asSequence().mapNotNull {
                        (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                    }, scanStarted)
                }
            }
        }
        api.onSmartActivity = { type ->
            scope.launch {
                if (api !== readyApi) return@launch
                if (type == "ClusterConfigReceived") mark("handshake")
                if (type == "RemoteIndexUpdated") mark("index")
                val wasConfirming = policy.confirming
                policy.invalidate(activityOnly = true)
                val opportunity = when (type) {
                    "DeviceConnected", "ClusterConfigReceived", "RemoteIndexUpdated" -> policy.peerHint()
                    else -> false
                }
                if (wasConfirming || opportunity) monitor.tick()
            }
        }
        scanTimed = false
        apiReadyAt = clock()
        policy.ready(if (preparingSince == 0L) 0 else clock() - preparingSince)
        if (overlap.isNotEmpty) scanOverlap(api)
        schedule(clock())
    }

    private fun scanOverlap(api: RestApi) {
        if (scanJob?.isActive == true) return
        scanJob = scope.launch {
            var retried = false
            while (api === readyApi && overlap.isNotEmpty) {
                // Give the native watcher one bounded batch to index the change.
                // A missing event still gets a targeted scan before idle can be confirmed.
                delay(policy.settings.debounceMs)
                val ranges = overlap.drain()
                if (ranges.isEmpty()) break
                var retry = false
                for ((id, subs) in ranges) for (sub in subs) {
                    if (api !== readyApi) return@launch
                    Log.i("SmartSync", "scan scope=" + if (sub == null) "folder" else "sub")
                    if (!api.smartScan(id, sub) && !retried && api === readyApi) {
                        // Retain a single bounded retry. SmartProbe independently tracks
                        // each failed range until the retry and an idle sample agree.
                        overlap.add(id, sub.orEmpty())
                        retry = true
                    }
                }
                retried = retried || retry
            }
        }
    }

    private fun probe(api: RestApi) {
        val token = epoch
        val generation = policy.generation
        val final = policy.verifying
        policy.beginProbe()
        mark("firstProbe")
        if (final && policy.confirming) mark("final")
        val revision = watcher.revision.get()
        work = scope.launch {
            try {
                if (final) {
                    watchCurrentFolders(api)
                    if (bridge.verifySmartIdle()) preparedWithFailures = false
                    else if (!bridge.smartFailed) {
                        policy.resample()
                        return@launch
                    }
                }
                Log.i("SmartSync", "probe begin")
                val e = api.smartProbe()
                // Keep the Android observer across the whole quiet period. The Go watcher
                // can still be coalescing a write when the final idle sample is taken.
                val transferring = e.state == SmartEvidence.State.ACTIVE || e.state == SmartEvidence.State.WAITING
                if (!final && !transferring) {
                    watchCurrentFolders(api)
                }
                if (token != epoch || api !== service.api) return@launch
                if (generation != policy.generation ||
                    api.smartRevision != e.revision || api.smartProgress != e.progress ||
                    watcher.hasUndelivered || watcher.revision.get() != revision || service.protectSession) {
                    policy.resample()
                    return@launch
                }
                Log.i("SmartSync", "probe state=${e.state} files=${e.files}")
                if (!scanTimed && e.state in setOf(SmartEvidence.State.COMPLETE, SmartEvidence.State.PARTIAL,
                        SmartEvidence.State.OFFLINE, SmartEvidence.State.WAITING)) {
                    // Upper bound only: one probe can cover both scanning and connecting.
                    Log.i("SmartSync", "firstIndexed ms=${clock() - apiReadyAt} files=${e.files}")
                    scanTimed = true
                }
                if (transferring && !overlap.isNotEmpty && scanJob?.isActive != true)
                    watcher.releaseAfterHandoff(
                        folderList.filter { it.fsWatcherEnabled }.maxOfOrNull { it.fsWatcherDelayS } ?: 0f,
                        policy.settings.idleMs,
                    )
                val wrongUid = AppPrefs.getRunAsRoot(prefs) && !AppPrefs.getLastCoreRunAsRoot(prefs)
                if (wrongUid) {
                    rootDenied = true
                    store.edit().putBoolean("rootDenied", true).apply()
                }
                if (e.state == SmartEvidence.State.COMPLETE || e.state == SmartEvidence.State.PARTIAL)
                    mark("available")
                val result = policy.observe(e, bridge.smartBusy || scanJob?.isActive == true,
                    wrongUid || preparedWithFailures || bridge.smartFailed)
                if (policy.confirming) mark("candidate")
                if (result != null && final && monitor.stillAllowed() && batteryAllowed() &&
                    api.smartRevision == e.revision && generation == policy.generation &&
                    api.smartProgress == e.progress && watcher.revision.get() == revision &&
                    !watcher.hasUndelivered && !service.protectSession) {
                    if (!wrongUid && (result == SmartPolicy.Result.SUCCESS || result == SmartPolicy.Result.PARTIAL))
                        api.confirmSmartCompletion(e) {
                            token == epoch && api === readyApi && policy.generation == generation &&
                                !watcher.hasUndelivered && watcher.revision.get() == revision &&
                                !service.protectSession && monitor.stillAllowed()
                        }
                    if (token != epoch || api !== readyApi) return@launch
                    if (policy.generation != generation || api.smartRevision != e.revision ||
                        api.smartProgress != e.progress || watcher.hasUndelivered ||
                        watcher.revision.get() != revision || service.protectSession ||
                        !monitor.stillAllowed() || !batteryAllowed()) policy.resample()
                    else finish(result)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (token == epoch && policy.observe(SmartEvidence(SmartEvidence.State.FAILED)) != null)
                    finish(SmartPolicy.Result.FAILED)
            } finally {
                if (token == epoch) {
                    work = null
                    monitor.tick()
                }
            }
        }
    }

    fun finish(result: SmartPolicy.Result) {
        Log.i("SmartSync", "finish reason=$result gen=${policy.generation}")
        if (once && result != SmartPolicy.Result.SUCCESS)
            Toast.makeText(service, if (unavailable) R.string.smart_no_folders else R.string.smart_incomplete,
                Toast.LENGTH_SHORT).show()
        epoch++
        work?.cancel()
        work = null
        scanJob?.cancel()
        scanJob = null
        readyApi?.onSmartActivity = null
        readyApi?.onSmartIndexed = null
        readyApi = null
        launching = false
        canLaunch = false
        preparingSince = 0
        ending = service.coreBusy
        if (!policy.settings.enabled) watcher.clear()
        if (result == SmartPolicy.Result.BLOCKED && policy.phase == SmartPolicy.Phase.VERIFY)
            emptyUntil = clock() + policy.settings.intervalMs
        policy.finish(result)
        save()
        if (policy.settings.enabled) {
            arm()
            if (!service.coreBusy) bridge.setSmartSleeping(true)
        }
        scope.launch { monitor.tick() }
    }
}
