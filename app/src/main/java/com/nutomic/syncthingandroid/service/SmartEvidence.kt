package com.nutomic.syncthingandroid.service

import com.nutomic.syncthingandroid.http.ApiClient
import com.nutomic.syncthingandroid.model.Config
import com.nutomic.syncthingandroid.model.Event
import com.nutomic.syncthingandroid.util.json
import java.io.IOException
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * One observation, never a certificate that the core may stop. The owner must match the
 * session, work generation and [revision] again after the idle period and a fresh probe.
 * Only [progress] (work actually advancing) can extend the no-progress deadline.
 */
data class SmartEvidence(
    val state: State,
    val revision: Long = 0,
    val progress: Long = 0,
    val files: Long = 0,
    val unresolved: Set<String> = emptySet(),
    val completeFolders: Set<String> = emptySet(),
) {
    enum class State { EMPTY, ACTIVE, WAITING, OFFLINE, PARTIAL, COMPLETE, FAILED }
}

/** Bounded by the shared relationships in the loaded config. No local-only devices/folders. */
internal data class SmartTarget(
    val id: String,
    val type: String,
    val devices: Set<String>,
    val path: String,
) {
    companion object {
        fun from(config: Config?, local: String?): List<SmartTarget>? {
            if (local.isNullOrBlank()) return null
            val enabled = config?.devices?.filterNot { it.paused || it.deviceID == local }
                ?.mapTo(hashSetOf()) { it.deviceID } ?: return null
            return config.folders?.mapNotNull { folder ->
                if (folder.paused) return@mapNotNull null
                val peers = folder.getSharedWithDevices().map { it.deviceID }.intersect(enabled)
                if (peers.isEmpty()) return@mapNotNull null
                if (folder.id.isBlank() || peers.any { it.isBlank() }) return null
                SmartTarget(folder.id, folder.type, peers, folder.path)
            }
        }
    }
}

// Intentionally no defaults from the UI models. A partial response cannot be idle or complete.
private data class Need(val needItems: Long, val needDeletes: Long, val needBytes: Long) {
    init { require(needItems >= 0 && needDeletes >= 0 && needBytes >= 0) }
    val empty get() = needItems == 0L && needDeletes == 0L && needBytes == 0L

    fun advancedFrom(old: Need) = needItems < old.needItems ||
        needDeletes < old.needDeletes || needBytes < old.needBytes
}

@Serializable
private data class Status(
    val state: String,
    val error: String,
    val errors: Long,
    val sequence: Long,
    val remoteSequence: Map<String, Long>,
    val needTotalItems: Long,
    val needDeletes: Long,
    val needBytes: Long,
    val localFiles: Long,
) {
    init { require(sequence >= 0 && localFiles >= 0 && errors >= 0) }
}

@Serializable
private data class Completion(
    val remoteState: String,
    val sequence: Long,
    val needItems: Long,
    val needDeletes: Long,
    val needBytes: Long,
)

@Serializable
private data class Connections(val connections: Map<String, Link>) {
    @Serializable
    data class Link(
        val connected: Boolean,
        val paused: Boolean,
        val startedAt: String,
        val primary: Primary? = null,
    )

    @Serializable
    data class Primary(val startedAt: String)
}

@Serializable
private data class ScanStats(val lastScan: String)

private data class Index(val sequence: Long, val need: Need, val connection: String? = null) {
    fun advancedFrom(old: Index) = sequence > old.sequence || need.advancedFrom(old.need)
}

private data class Share(val folder: String, val device: String? = null)

/** Only positive activity evidence may survive a partial read. Never publish
 * completions, recover scans or acknowledge targets from a timed-out sample. */
private class ObservedWork {
    val indexes = mutableMapOf<Share, Index>()
    var busy = false
    var waiting = false
    var files = 0L

    fun incomplete() = Sample(when {
        busy -> SmartEvidence.State.ACTIVE
        waiting -> SmartEvidence.State.WAITING
        else -> SmartEvidence.State.FAILED
    }, files, indexes)
}
private data class Sample(
    val state: SmartEvidence.State,
    val files: Long,
    val indexes: Map<Share, Index>,
    val unresolved: Set<String> = emptySet(),
    val completeFolders: Set<String> = emptySet(),
    val verifiedScans: Set<String> = emptySet(),
)

/**
 * Owned by one RestApi instance. Events invalidate candidates immediately. We use fresh
 * db/status and db/completion for decisions, even when no UI is collecting events.
 * All I/O happens outside the synchronized sections. Probes cannot overwrite one another.
 */
internal class SmartProbe {
    private val probes = Mutex()
    private var scope: Map<String, SmartTarget>? = null
    private var previous: Sample? = null
    private val scanned = mutableSetOf<String>()
    private data class FailedScan(val ticket: Long, val covered: Boolean)
    private val scanFailures = mutableMapOf<String, MutableMap<String, FailedScan>>()
    private var lastTicket = 0L
    private val links = mutableMapOf<String, String>()
    private var scans = 0
    private val counters = mutableMapOf<Pair<Share, String>, Long>()
    private val received = mutableMapOf<String, String>()
    private var confirmed: SmartEvidence? = null
    private var staleConfig = false

    @Volatile var revision = 0L
        private set
    @Volatile var progress = 0L
        private set

    @Synchronized
    fun configure(targets: List<SmartTarget>?) {
        val updated = targets?.associateBy { it.id }
        if (scope != updated || staleConfig) {
            scanned.removeAll { scope?.get(it) != updated?.get(it) }
            received.entries.removeAll { scope?.get(it.key) != updated?.get(it.key) }
            counters.clear()
            links.clear()
            scanFailures.keys.removeAll { scope?.get(it) != updated?.get(it) }
            previous = null
            revision++
        }
        scope = updated
        staleConfig = false
    }

    @Synchronized
    fun scanStarted(): Long {
        scans++
        revision++
        return ++lastTicket
    }

    @Synchronized
    fun scanFinished(folder: String, ok: Boolean, sub: String? = null, ticket: Long = lastTicket) {
        scans--
        val key = sub.orEmpty()
        if (!ok) {
            val failures = scanFailures.getOrPut(folder) { mutableMapOf() }
            if (failures.size >= 16 || key.isEmpty() || "" in failures) {
                // A large or ambiguous set must be repaired by a whole-folder scan.
                val newest = maxOf(ticket, failures.values.maxOfOrNull { it.ticket } ?: ticket)
                failures.clear()
                failures[""] = FailedScan(newest, false)
            } else if ((failures[key]?.ticket ?: -1) <= ticket) {
                failures[key] = FailedScan(ticket, false)
            }
        } else {
            // v2.2.0 returns from ScanFolderSubdirs synchronously. Still require
            // a subsequent clean idle status, and independent initial-scan proof.
            scanFailures[folder]?.replaceAll { path, old ->
                if (old.ticket < ticket && (key.isEmpty() || path == key || path.startsWith("$key/")))
                    FailedScan(ticket, true) else old
            }
        }
        revision++
    }

    @Synchronized
    fun invalidateConfig() {
        staleConfig = true
        revision++
    }

    // No filenames are retained. Duplicate scan ticks, progress reports and connection
    // heartbeats cannot keep an idle or stalled session alive.
    @Synchronized
    fun event(event: Event): Boolean {
        val targets = scope ?: return false
        val data = event.data ?: JsonObject(emptyMap())
        fun text(key: String) = (data[key] as? JsonPrimitive)?.contentOrNull
        fun number(key: String) = (data[key] as? JsonPrimitive)?.longOrNull
        val folder = text("folder")
        val device = text("device")
        val type = event.type ?: return false
        fun changed(share: Share, value: Long?): Boolean {
            if (value == null) return false
            val old = counters.put(share to type, value)
            if (old == value) return false
            if (value > (old ?: 0L)) progress++
            return true
        }
        when (type) {
            "ConfigSaved" -> staleConfig = true
            "DeviceConnected", "DeviceDisconnected", "ClusterConfigReceived",
            "DevicePaused", "DeviceResumed" -> {
                val peer = device ?: text("id") ?: return false
                if (targets.values.none { peer in it.devices }) return false
                val prior = links[peer]
                if (prior == type || type == "DeviceConnected" && prior == "ClusterConfigReceived") return false
                links[peer] = type
            }
            "FolderPaused", "FolderResumed" -> {
                val id = text("id") ?: return false
                if (id !in targets) return false
                scanned.remove(id)
            }
            "DownloadProgress" -> {
                var updated = false
                for ((id, value) in data) {
                    if (id !in targets || value !is JsonObject) continue
                    val bytes = value.values.sumOf {
                        ((it as? JsonObject)?.get("bytesDone") as? JsonPrimitive)?.longOrNull ?: 0L
                    }
                    if (changed(Share(id), bytes)) updated = true
                }
                if (!updated) return false
            }
            else -> {
                val target = targets[folder ?: return false] ?: return false
                if (device != null && device !in target.devices) return false
                val share = Share(folder, device)
                when (type) {
                    "StateChanged" -> {
                        if (text("to") == "starting") scanned.remove(folder)
                        if (text("from") == "scanning" && text("to") == "idle") scanned.add(folder)
                    }
                    "LocalIndexUpdated", "RemoteIndexUpdated" -> {
                        val value = number("sequence") ?: return false
                        if (device != null && device !in target.devices) return false
                        // Ignore a late or duplicate update after a newer delta was observed.
                        if (value <= (counters[share to type] ?: -1L) || !changed(share, value)) return false
                        if (device != null && (number("items") ?: 0L) > 0) received[folder] = device
                    }
                    "FolderScanProgress" -> if (!changed(share, number("current"))) return false
                    "RemoteDownloadProgress" -> {
                        val state = data["state"] as? JsonObject ?: return false
                        if (!changed(share, state.values.sumOf { (it as? JsonPrimitive)?.longOrNull ?: 0L })) {
                            return false
                        }
                    }
                    "ItemFinished" -> if (text("error").isNullOrEmpty()) progress++
                    "ItemStarted", "FolderErrors", "FolderWatchStateChanged" -> Unit
                    else -> return false
                }
            }
        }
        revision++
        return true
    }

    @Synchronized
    fun takeCompletions(
        evidence: SmartEvidence,
        folders: Set<String> = evidence.completeFolders,
    ): Map<String, String> {
        if (evidence !== confirmed || evidence.revision != revision) return emptyMap()
        return buildMap {
            for (id in folders) {
                if (id in evidence.completeFolders) received.remove(id)?.let { put(id, it) }
            }
        }
    }

    suspend fun read(
        startedAt: String?,
        get: suspend (String, Map<String, String>) -> String,
    ): SmartEvidence = probes.withLock {
        val start = revision
        val targets = synchronized(this) { scope?.takeUnless { staleConfig } }
        val observed = ObservedWork()
        val sample = try {
            withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                targets?.let { sample(it, startedAt, observed, get) }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.time.format.DateTimeParseException) {
            null
        }
        synchronized(this) {
            if (start != revision || scans > 0) {
                return@withLock SmartEvidence(SmartEvidence.State.ACTIVE, revision, progress)
            }
            sample?.verifiedScans?.forEach { scanFailures.remove(it) }
            // The transient repair acknowledgement is not a new index or a new connection.
            val current = sample?.copy(verifiedScans = emptySet())
                ?: observed.incomplete()
            val old = previous
            if (old != current) {
                revision++
                if (current.indexes.any { (key, now) ->
                        old?.indexes?.get(key)?.let { now.advancedFrom(it) } == true
                    }) progress++
                previous = current
            }
            val result = SmartEvidence(current.state, revision, progress, current.files,
                current.unresolved, current.completeFolders)
            confirmed = result.takeIf { it.completeFolders.isNotEmpty() }
            result
        }
    }

    private suspend fun sample(
        targets: Map<String, SmartTarget>,
        startedAt: String?,
        observed: ObservedWork,
        get: suspend (String, Map<String, String>) -> String,
    ): Sample {
        if (targets.isEmpty()) return Sample(SmartEvidence.State.EMPTY, 0L, emptyMap())
        val connected = json.decodeFromString<Connections>(get(ApiClient.URI_CONNECTIONS, emptyMap()))
            .connections.filterValues { it.connected && !it.paused }
        val indexes = observed.indexes
        var offline = false
        var failed = false
        var done = false
        var stats: Map<String, ScanStats>? = null
        val complete = mutableSetOf<String>()
        val unresolved = linkedSetOf<String>()
        val recovered = mutableSetOf<String>()
        for ((folder, target) in targets) {
            // Keep the failure domain tied to the configured sharing relationship.
            // These opaque runtime keys are never included in preferences exports or logs.
            fun missing(device: String) {
                if (unresolved.size < SmartPolicy.MAX_TARGETS) unresolved.add("${folder.length}:$folder$device")
            }
            val param = mapOf("folder" to folder)
            val status = readMember<Status> { get(ApiClient.URI_DB_STATUS, param) }
            val receives = target.type != Constants.FOLDER_TYPE_SEND_ONLY
            val sends = when (target.type) {
                Constants.FOLDER_TYPE_SEND_ONLY, Constants.FOLDER_TYPE_SEND_RECEIVE -> true
                Constants.FOLDER_TYPE_RECEIVE_ONLY, Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED -> false
                else -> throw IllegalArgumentException("Unknown folder direction")
            }
            var healthy = false
            var receiving = false
            if (status != null) {
                observed.files += status.localFiles
                val local = Need(status.needTotalItems, status.needDeletes, status.needBytes)
                indexes[Share(folder)] = Index(status.sequence, local)
                if (status.state in BUSY) {
                    observed.busy = true
                    continue
                }
                receiving = receives && !local.empty
                val seenLocal = synchronized(this) { counters[Share(folder) to "LocalIndexUpdated"] ?: 0L }
                if (status.sequence < seenLocal) observed.waiting = true
                healthy = status.sequence >= seenLocal &&
                    status.state == "idle" && status.error.isBlank() && status.errors == 0L
                if (healthy && synchronized(this) { folder !in scanned }) {
                    if (stats == null) stats = readMember<Map<String, ScanStats>> {
                        get("/rest/stats/folder", emptyMap())
                    }
                    val last = stats?.get(folder)?.lastScan
                    healthy = last != null && startedAt != null && runCatching {
                        OffsetDateTime.parse(last).toEpochSecond() >= OffsetDateTime.parse(startedAt).toEpochSecond()
                    }.getOrDefault(false)
                }
                if (healthy) {
                    val repaired = synchronized(this) { scanFailures[folder]?.values?.all { it.covered } }
                    if (repaired == true) recovered.add(folder)
                    if (repaired == false) healthy = false
                }
            }
            var all = healthy
            if (!healthy) failed = true
            // An error in one local file must not mask a remote pull still advancing.
            for (device in target.devices) {
                val link = connected[device]
                if (link == null) {
                    offline = true
                    all = false
                    missing(device)
                    continue
                }
                val peer = readMember<Completion> {
                    get(ApiClient.URI_DB_COMPLETION, param + ("device" to device))
                }
                if (peer == null || peer.remoteState != "valid") {
                    if (peer == null) failed = true else offline = true
                    all = false
                    missing(device)
                    continue
                }
                val connection = link.primary?.startedAt ?: link.startedAt
                val remote = Need(peer.needItems, peer.needDeletes, peer.needBytes)
                indexes[Share(folder, device)] = Index(peer.sequence, remote, connection)
                // remoteState comes from this connection's ClusterConfig. Both REST
                // sequences are local views: equality is only a consistency check.
                // A newer event is a lower bound even if both cached views agree.
                val seen = synchronized(this) {
                    counters[Share(folder, device) to "RemoteIndexUpdated"] ?: 0L
                }
                if (connection.isBlank() || connection.startsWith("0001-") || peer.sequence < seen ||
                    status != null && status.remoteSequence[device] != peer.sequence ||
                    receiving || sends && !remote.empty) {
                    observed.waiting = true
                    all = false
                    missing(device)
                } else if (healthy) done = true else missing(device)
            }
            if (all) complete.add(folder)
        }
        val state = when {
            observed.busy -> SmartEvidence.State.ACTIVE
            observed.waiting -> SmartEvidence.State.WAITING
            done && (failed || offline) -> SmartEvidence.State.PARTIAL
            failed -> SmartEvidence.State.FAILED
            offline -> SmartEvidence.State.OFFLINE
            done -> SmartEvidence.State.COMPLETE
            else -> SmartEvidence.State.FAILED
        }
        return Sample(state, observed.files, indexes, unresolved, complete, recovered)
    }

    // A stopped or broken folder can return an error while another is still transferring.
    private inline fun <reified T> readMember(fetch: () -> String): T? = try {
        json.decodeFromString<T>(fetch())
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val PROBE_TIMEOUT_MS = 15_000L
        val BUSY = setOf(
            "scanning", "scan-waiting", "sync-waiting", "sync-preparing",
            "syncing", "cleaning", "clean-waiting", "starting",
        )
    }
}
