package com.nutomic.syncthingandroid.service

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.nutomic.syncthingandroid.util.PreferenceManager

import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.json as jsonCodec

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * Names managed by the Syncthing core inside a synced folder stay local-only:
 * they are never forwarded to the provider and never treated as provider removals.
 */
internal fun isSyncthingInternalName(name: String): Boolean {
    // Match lib/fs.IsTemporary on the basename. Embedded text is part of a user filename.
    return name == ".stfolder" || name == ".stignore" || name == ".stversions" ||
        name.startsWith(".syncthing.") || name.startsWith("~syncthing~")
}

/** Local versions and retained backups from uncertain replacements may contain the only good copy. */
internal fun isDisposableBridgeMetadata(name: String): Boolean =
    name != ".stversions" && !name.startsWith(".syncthing.saf-bridge-") && isSyncthingInternalName(name)

/**
 * Recursive snapshot of a forwarded directory, RELATIVE paths -> [SafBridge.NodeInfo].
 * Syncthing-internal names are skipped. Shared by the per-bridge scan and the
 * stale-snapshot guards in [SafBridge.register]/[SafBridge.startAll].
 */
internal fun scanForwardedDir(dir: File): Map<String, SafBridge.NodeInfo> {
    return scanForwardedSubtree(dir, "")
}

internal fun scanForwardedSubtree(
    root: File,
    subtree: String,
): Map<String, SafBridge.NodeInfo> {
    val result = LinkedHashMap<String, SafBridge.NodeInfo>()
    val dir = if (subtree.isEmpty()) root else File(root, subtree)
    if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath()) ||
        dir.canonicalFile != (if (subtree.isEmpty()) root.canonicalFile else File(root.canonicalFile, subtree))
    ) {
        throw IOException("Forwarded subtree unavailable for ${dir.absolutePath}")
    }
    if (subtree.isNotEmpty()) {
        result[subtree] = SafBridge.NodeInfo(isDir = true)
    }
    fun walk(current: File, prefix: String) {
        val entries = current.listFiles()
            ?: throw IOException("Forwarded directory query failed for ${current.absolutePath}")
        for (entry in entries) {
            if (isSyncthingInternalName(entry.name)) {
                continue
            }
            if (Files.isSymbolicLink(entry.toPath())) {
                throw IOException("Cannot mirror symbolic links through a DocumentsProvider")
            }
            val path = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
            if (entry.isDirectory) {
                result[path] = SafBridge.NodeInfo(isDir = true)
                walk(entry, path)
            } else {
                result[path] = SafBridge.NodeInfo(isDir = false, size = entry.length(), mtime = entry.lastModified())
            }
        }
    }
    walk(dir, subtree)
    return result
}

/**
 * Forwards "special" folders that have no real filesystem path (DocumentsProvider
 * roots exposed by other apps, e.g. fcitx5-android's data root) into the Syncthing
 * core.
 *
 * The core only understands real paths, and provider content is only reachable
 * through content URIs, so [SafBridge] keeps the forwarded folder in sync with the
 * provider. The forwarded directory is the Syncthing working tree and is maintained as a
 * mirror of the provider tree; no additional staging copy is kept:
 *
 * ```
 * DocumentsProvider  <-forward->  files/saf-bridge/<hash>/  <-sync->  Syncthing core
 * ```
 *
 * A bridge is registered whenever the user picks a SAF location whose authority is
 * NOT the externalstorage provider (that one is mapped to a real path directly).
 * The mapping (forwarded dir -> tree uri) and the last-forwarded snapshot are
 * persisted, so bridges survive restarts; call [startAll] from the service and
 * [stopAll] on shutdown.
 *
 * Forwarding semantics (documented for future readers):
 *  - Every pass snapshots both sides and diffs them against the last-forwarded
 *    snapshot (three-way merge), so "deleted on one side" and "changed on the
 *    other" are told apart and deletions cannot ping-pong.
 *  - If a path changed on BOTH sides since the last pass, the forwarded-dir side
 *    wins, except that an edited directory subtree wins a file/directory replacement
 *    conflict so its children are not discarded. A removed provider parent is kept
 *    long enough to copy any changed forwarded child back up.
 *  - SAF does not provide reliable, precise recursive filesystem notifications comparable to
 *    inotify. Provider observers are treated as change hints, while reconciliation remains the
 *    source of truth; a periodic full reconciliation is always retained as a fallback.
 */
class SafBridge internal constructor(
    private val context: Context,
    private val io: CoroutineDispatcher,
    private val treeFactory: (Uri) -> SafTree,
) {
    constructor(context: Context) : this(context, Dispatchers.IO, { DocumentFileSafTree(context, it) })

    companion object {

        private const val TAG = "SafBridge"
        private const val CHECK_TIMEOUT_MS = 90_000L
        private const val EMPTY_CONFIRM_MS = 5_000L
        private val fullScans = AtomicLong()
        private val scopedScans = AtomicLong()

        /** Pref holding the JSON map "forwarded dir absolute path" -> "tree uri". */
        internal const val PREF_MAPPINGS = "saf_bridge_mappings"

        /** Directory (inside the app's files dir) holding all forwarded folders. */
        private const val BRIDGE_ROOT_NAME = "saf-bridge"

        /**
         * Returns true if the given SAF result must be forwarded instead of being
         * mapped to a real path (i.e. it is a third-party DocumentsProvider root).
         */
        fun requiresBridge(uri: Uri): Boolean {
            return "com.android.externalstorage.documents" != uri.authority
        }

        /** Short stable dir-name fragment for a tree uri. */
        fun hashOf(uri: Uri): String {
            val digest = MessageDigest.getInstance("MD5").digest(uri.toString().toByteArray())
            return digest.joinToString("") { String.format("%02x", it) }.substring(0, 12)
        }
    }

    private val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    // Not part of the default preferences exported in a configuration backup.
    private val recovery = context.getSharedPreferences("saf_recovery", Context.MODE_PRIVATE)
    private val snapshotStore: SnapshotStore = SharedPreferencesSnapshotStore(prefs)
    private val bridgeRoot = File(context.filesDir, BRIDGE_ROOT_NAME)
    private var scope = CoroutineScope(SupervisorJob() + io)
    private val lifecycleLock = Any()
    // A pass holds a shared lease only while doing synchronous I/O. Import first
    // retires every generation, then waits for in-flight provider calls to return.
    private val operations = ReentrantReadWriteLock(true)
    @Volatile private var pausedForImport = false
    private var resumeRequested = false
    private val bridges = LinkedHashMap<String, Bridge>()
    private val unavailable = HashSet<String>()
    private val revisions = AtomicLong()
    @Volatile private var sleeping = false
    @Volatile private var initialization: Job? = null
    @Volatile private var checkedBeforeSleep = false
    private var nextGeneration = 0L
    @Volatile
    private var started = false

    /**
     * Invoked by a bridge whenever it changed the forwarded directory in a way the
     * Syncthing core must pick up (files/dirs created, updated or deleted on the
     * forwarded side). The core does not watch the forwarded dir reliably (app-private
     * path, no SAF notifications), so without this the core index would go stale until
     * the next periodic rescan - e.g. right after a fresh install + config import the
     * bridge pulls the provider content in AFTER the core's initial scan already ran,
     * leaving the UI on "0 files".
     *
     * Injected by [SyncthingService] once the REST API is available; null while the
     * service is down (no-op). Kept as a plain function reference so [SafBridge] stays
     * decoupled from the REST layer.
     */
    @Volatile var onForwardedDirChanged: ((folderPath: String) -> Unit)? = null

    val smartBusy: Boolean
        get() = initialization?.isActive == true || synchronized(lifecycleLock) {
            bridges.values.any { it.busy }
        }

    val smartFailed: Boolean
        get() = synchronized(lifecycleLock) {
            unavailable.isNotEmpty() || bridges.values.any { it.failed }
        }

    fun smartReady(path: String): Boolean = synchronized(lifecycleLock) {
        bridges[path]?.let { isCurrentLocked(it) && it.verified && !it.failed } == true
    }

    internal fun callbackGeneration(path: String): Long? = synchronized(lifecycleLock) {
        bridges[path]?.takeIf(::isCurrentLocked)?.generation
    }

    fun writebackConfirmed(path: String): Boolean {
        if (!isForwardedPath(path)) return true
        return synchronized(lifecycleLock) {
            bridges[path]?.let {
                isCurrentLocked(it) && it.idleVerified && !it.checking && !it.failed &&
                    loadMappings()[path] == it.uri.toString()
            } == true
        }
    }

    /**
     * A failed provider must never expose a partly reconstructed mirror to the core.
     * For mixed sessions allow an unchanged, previously verified tree only. The
     * failing mapping stays unconfirmed, including when this conservative check passes.
     */
    suspend fun safeWhileUnavailable(
        path: String,
        markerName: String = "",
    ): Boolean = withContext(io) {
        val epoch: Long
        val previous = synchronized(lifecycleLock) {
            epoch = nextGeneration
            bridges[path]
        }
        val uri = loadMappings()[path] ?: return@withContext false
        val stateKey = hashOf(Uri.parse(uri))
        val prefKey = SharedPreferencesSnapshotStore.STATE_PREFIX + stateKey
        val serialized = prefs.getString(prefKey, null) ?: return@withContext false
        if (!validMirror(path) || previous?.checking == true) return@withContext false
        val root = File(path)
        val identity = directoryIdentity(path) ?: return@withContext false
        try {
            val folder = configuredFolder(path)
            val marker = markerName.ifEmpty { folder?.marker ?: Constants.FILENAME_STFOLDER }
            if (folder != null && folder.marker != marker) return@withContext false
            val sentinel = markerIdentity(path, marker) ?: return@withContext false
            if (!boundToMirror(path, stateKey, uri, folder)) return@withContext false
            val snapshot = loadState(stateKey)
            val mirror = scanForwardedDir(root)
            if (snapshot.keys != mirror.keys) return@withContext false
            for ((relative, expected) in snapshot) {
                val current = mirror.getValue(relative)
                val matches = when {
                    expected.isDir != current.isDir -> false
                    expected.isDir -> true
                    expected.size != current.size -> false
                    expected.contentHash != null ->
                        ContentHasher.sha256(File(root, relative)) == expected.contentHash
                    else -> expected.mtime > 0 && expected.mtime == current.mtime
                }
                if (!matches) return@withContext false
            }
            if (directoryIdentity(path) != identity || markerIdentity(path, marker) != sentinel) return@withContext false
            synchronized(lifecycleLock) {
                started && !pausedForImport && nextGeneration == epoch &&
                    previous === bridges[path] && previous?.checking != true &&
                    prefs.getString(prefKey, null) == serialized && loadMappings()[path] == uri &&
                    rememberSession(path, stateKey, uri, identity, folder)
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** Switch the periodic timer only. Do not tear down a pending provider write or its observers. */
    fun setSmartSleeping(sleeping: Boolean) {
        setSleeping(sleeping, catchUp = true)
    }

    private fun setSleeping(value: Boolean, catchUp: Boolean) {
        synchronized(lifecycleLock) {
            if (sleeping == value) return
            sleeping = value
            bridges.values.forEach { it.setSleeping(value, catchUp) }
            if (!value) checkedBeforeSleep = false
        }
    }

    /** A legal network check doubles as the missed-notification fallback for every mapping. */
    suspend fun prepareSmartStart(): Boolean = withContext(io) {
        if (withTimeoutOrNull(CHECK_TIMEOUT_MS) { initialization?.join(); true } != true) {
            return@withContext false
        }
        setSleeping(false, catchUp = false)
        checkMappings(starting = true)
    }

    /** Return false on a new change, a stale generation or an unverified write. */
    suspend fun verifySmartIdle(): Boolean = withContext(io) {
        val before = revisions.get()
        val clean = checkMappings(starting = false) && before == revisions.get() && !smartBusy
        checkedBeforeSleep = clean
        clean
    }

    private suspend fun checkMappings(starting: Boolean): Boolean = coroutineScope {
        val current = synchronized(lifecycleLock) { bridges.values.toList() }
        val results = current.map { bridge ->
            async { bridge.awaitVerification(starting) }
        }.awaitAll()
        results.all { it } && synchronized(lifecycleLock) {
            started && unavailable.isEmpty() && bridges.values.toList() == current
        }
    }

    // Same directory, same SAF grant, and a known unfinished session. Only in this case
    // can a missing forwarded child represent a pending core deletion after a crash.
    private fun directoryIdentity(path: String): String? = try {
        Files.readAttributes(
            File(path).toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
        ).takeIf { it.isDirectory }?.let { attributes ->
            attributes.fileKey()?.toString() ?: attributes.creationTime()
                .takeIf { it.toMillis() > 0L }?.let { "created-$it" }
        }
    } catch (_: Exception) {
        null
    }

    @Serializable
    private data class Binding(
        val path: String,
        val uri: String,
        val directory: String,
        val folderId: String,
        val marker: String,
        val sentinel: String?,
    )

    private fun configuredFolder(path: String): BackupConfig.Folder? {
        val config = Constants.getConfigFile(context)
        if (!config.exists()) return null
        return BackupConfig.read(config).firstOrNull { it.path == path }
    }

    private fun validMarker(marker: String): Boolean =
        !File(marker).isAbsolute && '\\' !in marker && marker.split('/').none { it in setOf("", ".", "..") }

    private fun containedMarker(path: String, marker: String): Boolean {
        if (!validMirror(path) || !validMarker(marker)) return false
        var current = File(path)
        for (part in marker.split('/')) {
            current = File(current, part)
            if (Files.isSymbolicLink(current.toPath())) return false
        }
        return true
    }

    private fun markerIdentity(path: String, marker: String): String? {
        if (!containedMarker(path, marker)) return null
        val root = File(path)
        val sentinel = File(root, marker)
        return try {
            if (sentinel.canonicalFile != File(root.canonicalFile, marker)) return null
            val attributes = Files.readAttributes(
                sentinel.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
            )
            if (!attributes.isDirectory && !attributes.isRegularFile) return null
            attributes.fileKey()?.toString() ?: attributes.creationTime().toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun boundToMirror(path: String, key: String, uri: String, folder: BackupConfig.Folder?): Boolean {
        val marker = folder?.marker ?: Constants.FILENAME_STFOLDER
        if (!containedMarker(path, marker)) return false
        val identity = directoryIdentity(path) ?: return false
        // Legacy builds recorded only a directory file key in saf_recovery.
        val previous = recovery.getString(key, null)
        if (previous != null && previous != identity) return false
        val serialized = recovery.getString("binding_$key", null) ?: return true
        val bound = runCatching { jsonCodec.decodeFromString<Binding>(serialized) }.getOrNull() ?: return false
        if (bound.path != path || bound.uri != uri || bound.directory != identity) return false
        // The picker may have registered the tree before its first configuration save.
        if (bound.folderId.isEmpty() && bound.sentinel == null && folder != null) {
            return marker == bound.marker || markerIdentity(path, marker) != null
        }
        return (bound.folderId.isEmpty() || bound.folderId == folder?.id) && bound.marker == marker &&
            (bound.sentinel == null || bound.sentinel == markerIdentity(path, marker))
    }

    private fun rememberSession(
        path: String, key: String, uri: String, identity: String, folder: BackupConfig.Folder?,
    ): Boolean {
        val marker = folder?.marker ?: Constants.FILENAME_STFOLDER
        if (!boundToMirror(path, key, uri, folder) || directoryIdentity(path) != identity) return false
        val binding = Binding(path, uri, identity, folder?.id.orEmpty(), marker, markerIdentity(path, marker))
        val json = jsonCodec.encodeToString(binding)
        if (recovery.getString(key, null) == identity && recovery.getString("binding_$key", null) == json) return true
        return recovery.edit().putString(key, identity).putString("binding_$key", json).commit()
    }

    private fun recovering(path: String, key: String): Boolean {
        if (!recovery.contains(key)) return false
        return runCatching {
            val uri = loadMappings()[path] ?: return false
            val folder = configuredFolder(path)
            boundToMirror(path, key, uri, folder) &&
                markerIdentity(path, folder?.marker ?: Constants.FILENAME_STFOLDER) != null
        }.getOrDefault(false)
    }

    /** Snapshot entry of one path in a forwarded/provider tree. */
    @Serializable
    data class NodeInfo(
        val isDir: Boolean,
        val size: Long = 0,
        val mtime: Long = 0,
        val contentHash: String? = null,
    )

    private fun loadMappings(): MutableMap<String, String> {
        val stored = prefs.getString(PREF_MAPPINGS, null) ?: return LinkedHashMap()
        return try {
            LinkedHashMap(jsonCodec.decodeFromString<Map<String, String>>(stored))
        } catch (e: Exception) {
            Log.w(TAG, "loadMappings: Corrupt mapping pref, resetting")
            LinkedHashMap()
        }
    }

    private fun saveMappings(mappings: Map<String, String>) {
        // commit() on purpose: callers (register/reauthorize/unregister) must be
        // able to rely on the mapping being readable immediately afterwards.
        prefs.edit().putString(PREF_MAPPINGS, jsonCodec.encodeToString(mappings)).commit()
    }

    private fun commitMappingsAndRemoveStates(
        mappings: Map<String, String>,
        stateKeys: Set<String>,
    ) {
        // Mapping and state cleanup must be one preference transaction. A bridge generation
        // still in flight is additionally checked under [lifecycleLock] before it can commit.
        val editor = prefs.edit().putString(PREF_MAPPINGS, jsonCodec.encodeToString(mappings))
        stateKeys.forEach { editor.remove(SharedPreferencesSnapshotStore.STATE_PREFIX + it) }
        editor.commit()
        recovery.edit().also { editor ->
            stateKeys.forEach { editor.remove(it).remove("binding_$it") }
        }.commit()
    }

    private fun loadState(stateKey: String): Map<String, NodeInfo> {
        return snapshotStore.loadBridge(stateKey)
    }

    private fun saveState(stateKey: String, state: Map<String, NodeInfo>) {
        if (!snapshotStore.replaceFullSnapshot(stateKey, state)) {
            throw IOException("Could not commit snapshot for $stateKey")
        }
    }

    /**
     * True while the persisted snapshot for [stateKey] still matches the current
     * forwarded directory, i.e. mirroring may safely continue where it left off.
     *
     * False when the forwarded dir is missing or no longer holds paths the
     * snapshot records. Such a stale snapshot must be dropped BEFORE the next
     * pass, otherwise the empty forwarded dir is read as "everything was deleted"
     * and those deletions are propagated INTO the provider (wiping the user's
     * data; ".stfolder"-style internal names are filtered and would survive).
     *
     * A snapshot can go stale without being cleared: a forward pass that was
     * still in flight when the folder was removed re-persists its snapshot after
     * unregister cleared the prefs, a crash can interrupt unregister between the
     * pref removal and the directory delete, or a config import can restore a
     * snapshot for a wiped directory.
     */
    private enum class SnapshotMatch {
        MATCH,
        STALE,
        UNKNOWN,
    }

    private fun snapshotMatchesForwardedDir(folderPath: String, stateKey: String): SnapshotMatch {
        return try {
            if ((recovery.contains(stateKey) || recovery.contains("binding_$stateKey")) &&
                !recovering(folderPath, stateKey)) return SnapshotMatch.UNKNOWN
            val state = loadState(stateKey)
            if (state.isEmpty()) {
                return SnapshotMatch.MATCH
            }
            val dir = File(folderPath)
            if (!dir.isDirectory) {
                return SnapshotMatch.STALE
            }
            val present = scanForwardedDir(dir)
            if (state.keys.all { present.containsKey(it) } || recovering(folderPath, stateKey)) {
                SnapshotMatch.MATCH
            } else {
                SnapshotMatch.STALE
            }
        } catch (e: IOException) {
            Log.w(TAG, "snapshotMatchesForwardedDir: Forwarded scan unavailable")
            SnapshotMatch.UNKNOWN
        }
    }

    /**
     * Registers a bridge for [uri] (idempotent) and returns the forwarded folder
     * path that must be stored as folder.path in the Syncthing config.
     */
    fun register(uri: Uri): String {
        val folderPath = File(bridgeRoot, hashOf(uri)).absolutePath
        val bridgeToStart: Bridge?
        synchronized(lifecycleLock) {
            check(!pausedForImport && validMirror(folderPath)) { "SAF mapping temporarily unavailable" }
            unavailable.remove(folderPath)
            val mappings = loadMappings()
            if (mappings[folderPath] != uri.toString()) {
                mappings[folderPath] = uri.toString()
                saveMappings(mappings)
            }
            val bridge = bridges[folderPath] ?: run {
                var providerFirstBootstrap = false
                // Re-adding a folder whose forwarded dir is gone/emptied while a
                // stale snapshot survived (e.g. an in-flight pass re-persisted it
                // after the folder removal): diffing against it would read the
                // empty dir as deletions and wipe the provider. Start from a clean
                // snapshot so the provider content is PULLED instead.
                when (snapshotMatchesForwardedDir(folderPath, hashOf(uri))) {
                    SnapshotMatch.STALE -> {
                        Log.i(TAG, "register: Stale snapshot, dropping it")
                        snapshotStore.clearBridge(hashOf(uri))
                        providerFirstBootstrap = true
                    }
                    SnapshotMatch.UNKNOWN -> {
                        Log.w(TAG, "register: Cannot validate snapshot, keeping it")
                    }
                    SnapshotMatch.MATCH -> Unit
                }
                Bridge(
                    folderPath,
                    uri,
                    ++nextGeneration,
                    providerFirstBootstrap,
                ).also { bridges[folderPath] = it }
            }
            bridgeToStart = if (started) bridge else null
        }
        bridgeToStart?.start(initial = true)
        return folderPath
    }

    /** Returns true if [folderPath] is a forwarded folder managed by a bridge. */
    fun isForwarded(folderPath: String): Boolean {
        return loadMappings().containsKey(folderPath)
    }

    /** Returns true if [path] lives under the forwarding root (regardless of state). */
    fun isForwardedPath(path: String): Boolean {
        return path.startsWith(bridgeRoot.absolutePath + File.separator)
    }

    private fun validMirror(path: String): Boolean {
        val dir = File(path)
        return dir.parentFile == bridgeRoot && dir.name !in setOf(".", "..") &&
            !Files.isSymbolicLink(dir.toPath()) && !Files.isSymbolicLink(bridgeRoot.toPath())
    }

    private fun safeRelativePath(path: String): Boolean =
        validMarker(path) && path.split('/').none(::isSyncthingInternalName)

    /**
     * True if [uri] still carries a persisted read+write grant. Grants are revoked
     * by clearing app data / reinstalling, even though a config import may have
     * restored the mapping itself (the backup includes shared preferences).
     */
    private fun hasUsableGrant(uri: Uri): Boolean {
        return context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    }

    /**
     * True for a folder that is configured to live in the forwarding root but whose
     * bridge is not usable: either the mapping is gone, or the mapping was restored
     * by a config import while the SAF grant was lost (fresh install + import).
     */
    fun needsAuthorization(path: String): Boolean {
        if (!isForwardedPath(path)) {
            return false
        }
        val uriString = loadMappings()[path] ?: return true
        return !hasUsableGrant(Uri.parse(uriString))
    }

    /**
     * Re-creates the bridge for an already-configured forwarded folder after its
     * authorization was lost (fresh install + config import). The folder path is
     * kept EXACTLY as-is so the imported config keeps working without a rewrite.
     */
    fun reauthorize(folderPath: String, uri: Uri): Boolean {
        if (!validMirror(folderPath)) return false
        val bridgeToStart: Bridge?
        synchronized(lifecycleLock) {
            if (pausedForImport) return false
            val mappings = loadMappings()
            val oldUri = bridges[folderPath]?.uri ?: mappings[folderPath]?.let(Uri::parse)
            val key = hashOf(uri)
            if (oldUri != uri) {
                val directory = File(folderPath)
                val occupied = directory.exists() && runCatching {
                    Files.newDirectoryStream(directory.toPath()).use { entries ->
                        entries.any { !isSyncthingInternalName(it.fileName.toString()) }
                    }
                }.getOrDefault(true)
                if (occupied || mappings.any { it.key != folderPath && it.value == uri.toString() } ||
                    oldUri != null && recovery.contains(hashOf(oldUri)) ||
                    recovery.contains(key) || recovery.contains("binding_$key") ||
                    bridges[folderPath]?.checking == true) {
                    Log.w(TAG, "Cannot remap a bridge with unverified work")
                    return false
                }
            }
            unavailable.remove(folderPath)
            val oldBridge = bridges.remove(folderPath)
            oldBridge?.stop()
            mappings[folderPath] = uri.toString()
            // Regranting the same tree after a failed write must preserve the prior
            // three-way baseline. A fresh install or different tree still pulls first.
            val resume = oldUri == uri && (recovery.contains(key) ||
                recovery.contains("binding_$key") ||
                prefs.contains(SharedPreferencesSnapshotStore.STATE_PREFIX + key))
            if (resume) {
                saveMappings(mappings)
            } else {
                val stateKeys = buildSet {
                    oldUri?.let { add(hashOf(it)) }
                    add(hashOf(uri))
                }
                commitMappingsAndRemoveStates(mappings, stateKeys)
            }
            val bridge = Bridge(folderPath, uri, ++nextGeneration, providerFirstBootstrap = !resume,
                validateBaseline = resume)
            bridges[folderPath] = bridge
            bridgeToStart = if (started) bridge else null
        }
        bridgeToStart?.start(initial = true)
        return true
    }

    /**
     * Drops the bridge for [folderPath], removes the persisted mapping/state and
     * deletes the forwarded directory (call when the folder is removed in the UI).
     * Safe to call for non-forwarded paths: they are ignored.
     */
    fun unregister(folderPath: String) {
        synchronized(lifecycleLock) {
            if (pausedForImport) return
            unavailable.remove(folderPath)
            val bridge = bridges.remove(folderPath)
            val mappings = loadMappings()
            val uriString = mappings.remove(folderPath)
            if (bridge == null && uriString == null) {
                return
            }
            // Invalidate before clearing persisted state. Any in-flight pass that reaches its
            // commit gate after this point fails the generation check.
            bridge?.stop()
            val stateKeys = buildSet {
                bridge?.uri?.let { add(hashOf(it)) }
                uriString?.let { add(hashOf(Uri.parse(it))) }
            }
            commitMappingsAndRemoveStates(mappings, stateKeys)
        }
        if (validMirror(folderPath)) File(folderPath).deleteRecursively()
    }

    /** Starts the forwarding loops for all persisted mappings (idempotent). */
    fun startAll() {
        val bridgesToStart: List<Bridge>
        synchronized(lifecycleLock) {
            if (pausedForImport) {
                resumeRequested = true
                return
            }
            if (started) {
                return
            }
            started = true
            bridgeRoot.mkdirs()
            val mappings = loadMappings()
            if (mappings.isEmpty()) {
                Log.i(TAG, "startAll: No forwarded folders registered")
                return
            }
            val staleStateKeys = LinkedHashSet<String>()
            val created = ArrayList<Bridge>()
            for ((folderPath, uriString) in mappings) {
                val uri = Uri.parse(uriString)
                if (!validMirror(folderPath) || !hasUsableGrant(uri)) {
                    // Grant revoked by clear-data/reinstall; the config import restored
                    // the mapping but only re-picking the folder can restore access.
                    unavailable.add(folderPath)
                    bridges.remove(folderPath)?.stop()
                    Log.i(TAG, "Skipped unavailable SAF mapping")
                    continue
                }
                // Fresh or foreign forwarded dir (config imported onto a wiped install,
                // crash interrupted a folder removal, ...): start from an empty snapshot
                // so provider content is PULLED instead of being diffed against a stale
                // snapshot (which could produce bogus provider deletions).
                // In sleep, defer the expensive snapshot walk until the first actual
                // reconciliation. A path hint must then widen to a full pass.
                val match = if (sleeping) SnapshotMatch.UNKNOWN
                    else snapshotMatchesForwardedDir(folderPath, hashOf(uri))
                val providerFirstBootstrap = when (match) {
                    SnapshotMatch.STALE -> {
                        Log.i(TAG, "startAll: Stale snapshot, dropping it")
                        staleStateKeys.add(hashOf(uri))
                        true
                    }
                    SnapshotMatch.UNKNOWN -> false
                    SnapshotMatch.MATCH -> false
                }
                val bridge = Bridge(
                    folderPath,
                    uri,
                    ++nextGeneration,
                    providerFirstBootstrap,
                    validateBaseline = match == SnapshotMatch.UNKNOWN,
                )
                bridges[folderPath] = bridge
                created.add(bridge)
            }
            if (staleStateKeys.isNotEmpty()) {
                commitMappingsAndRemoveStates(mappings, staleStateKeys)
            }
            bridgesToStart = created
            if (sleeping) {
                initialization = scope.launch { bridgesToStart.forEach { it.start() } }
                return
            }
        }
        bridgesToStart.forEach { it.start() }
    }

    fun stopAll() {
        synchronized(lifecycleLock) {
            ++nextGeneration
            resumeRequested = false
            started = false
            checkedBeforeSleep = false
            initialization = null
            unavailable.clear()
            bridges.values.forEach { it.stop() }
            bridges.clear()
            scope.cancel()
            // Fresh scope so the singleton instance can be started again by the service.
            scope = CoroutineScope(SupervisorJob() + io)
        }
    }

    /** Stops active sessions before an on-disk config/preferences replacement. */
    fun pauseForConfigImport(): Boolean = synchronized(lifecycleLock) {
        check(!pausedForImport)
        val wasStarted = started
        pausedForImport = true
        stopAll()
        resumeRequested = wasStarted
        wasStarted
    }

    internal fun awaitImportBoundary(): Boolean {
        check(pausedForImport)
        val barrier = operations.writeLock()
        if (!barrier.tryLock(10L, TimeUnit.SECONDS)) return false
        barrier.unlock()
        return true
    }

    /**
     * Snapshots describe this installation's physical mirror. Never use another
     * installation's snapshots or take an older one from the selected backup.
     * Keep local snapshots and pending work only for the original tree + folder.
     * Reject an ambiguous replacement before the first live file is renamed.
     */
    internal fun prepareImportedMappings(
        imported: MutableMap<String, Any>,
        incoming: List<BackupConfig.Folder>,
    ): Boolean {
        check(pausedForImport)
        fun mappings(value: Any?): Map<String, String> = if (value == null) emptyMap()
            else jsonCodec.decodeFromString(value as String)
        return try {
            val current = mappings(prefs.all[PREF_MAPPINGS])
            val next = mappings(imported[PREF_MAPPINGS])
            imported.keys.removeAll { it.startsWith(SharedPreferencesSnapshotStore.STATE_PREFIX) }
            val forwarded = incoming.filter { isForwardedPath(it.path) }
            if (forwarded.any { !validMirror(it.path) || !containedMarker(it.path, it.marker) ||
                    !next.containsKey(it.path) && File(it.path).exists() }) return false
            if (current.isEmpty() && next.isEmpty()) return true
            if (next.values.distinct().size != next.size) return false
            val config = Constants.getConfigFile(context)
            val old = if (config.exists()) BackupConfig.read(config) else emptyList()
            for ((path, value) in current) {
                val key = hashOf(value.toUri())
                val prior = old.singleOrNull { it.path == path }
                val replacement = incoming.singleOrNull { it.path == path }
                val same = next[path] == value && replacement != null && replacement == prior
                if (!same) {
                    // A new tree must not consume an old mirror's staged edits.
                    if (recovery.contains(key) || next.containsKey(path) && File(path).exists()) return false
                    continue
                }
                if (!validMirror(path)) return false
                val snapshotKey = SharedPreferencesSnapshotStore.STATE_PREFIX + key
                val serialized = prefs.getString(snapshotKey, null)
                if (serialized != null || recovery.contains(key)) {
                    if (serialized == null || !boundToMirror(path, key, value, prior)) return false
                    val snapshot = loadState(key)
                    if (snapshot.keys.any { !safeRelativePath(it) }) return false
                    if (recovery.contains(key) && !recovering(path, key)) return false
                    imported[snapshotKey] = serialized
                }
            }
            for ((path, value) in next) {
                val uri = value.toUri()
                val folder = incoming.singleOrNull { it.path == path } ?: return false
                if (uri.scheme != "content" || uri.authority.isNullOrBlank() ||
                    !containedMarker(path, folder.marker)) return false
                if (current[path] != value && (File(path).exists() ||
                        recovery.contains(hashOf(uri)) || recovery.contains("binding_${hashOf(uri)}"))) return false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Re-reads mappings and snapshots after a config/preferences replacement. */
    fun resumeAfterConfigImport(wasStarted: Boolean) {
        val resume = synchronized(lifecycleLock) {
            if (!pausedForImport) return
            pausedForImport = false
            resumeRequested.also { resumeRequested = false }
        }
        if (resume && (wasStarted || !started)) {
            // On timeout a blocking provider call can still be returning. Its old
            // generation cannot commit. Delay restarting until its I/O lease ends.
            val barrier = operations.writeLock()
            if (barrier.tryLock()) {
                barrier.unlock()
                startAll()
            } else {
                scope.launch {
                    barrier.lock()
                    barrier.unlock()
                    if (kotlin.coroutines.coroutineContext[Job]?.isActive == true) startAll()
                }
            }
        }
    }

    private fun isCurrent(bridge: Bridge): Boolean {
        synchronized(lifecycleLock) {
            return isCurrentLocked(bridge)
        }
    }

    private fun isCurrentLocked(bridge: Bridge): Boolean {
        return !pausedForImport && started && bridges[bridge.folderPath]?.generation == bridge.generation &&
            bridges[bridge.folderPath] === bridge && bridge.active &&
            bridge.generationGate.isCurrent(bridge.generation)
    }

    private data class ScopeScan(
        val scope: String,
        val saf: Map<String, NodeInfo>,
        val forwarded: Map<String, NodeInfo>,
    )

    private inner class Bridge(
        val folderPath: String,
        val uri: Uri,
        val generation: Long,
        providerFirstBootstrap: Boolean,
        private var validateBaseline: Boolean = false,
    ) {

        private val stateKey = hashOf(uri)
        private val forwardedDir = File(folderPath)
        private var mirrorIdentity: String? = null
        private var activeMarker = Constants.FILENAME_STFOLDER
        private var markerToken: String? = null
        private val tree: SafTree by lazy {
            treeFactory(uri).also { if (it is DocumentFileSafTree) it.canCommit = ::canMutate }
        }

        /** Recheck the lease after blocking I/O, before publishing a staged write. */
        private fun canMutate(): Boolean =
            isCurrent(this) && validMirror(folderPath) && mirrorIdentity == directoryIdentity(folderPath) &&
                markerIdentity(folderPath, activeMarker) == markerToken && hasUsableGrant(uri)

        private fun checkedChild(relative: String): File {
            if (!safeRelativePath(relative) || !canMutate()) throw IOException("Retired SAF operation")
            val child = File(forwardedDir, relative)
            if (child.canonicalFile != File(forwardedDir.canonicalFile, relative) ||
                Files.isSymbolicLink(child.toPath())) throw IOException("Unsafe forwarded path")
            return child
        }
        @Volatile var failed = false
            private set
        @Volatile var verified = false
            private set
        @Volatile var idleVerified = false
            private set
        @Volatile private var timedOut = false
        val checking: Boolean get() = scheduler?.busy == true
        val busy: Boolean get() = !timedOut && checking
        private var emptySafScans = 0
        val generationGate = GenerationGate(generation)
        private val dirtyPaths = DirtyPathTracker()
        @Volatile
        private var providerFirstBootstrap = providerFirstBootstrap
        private val startStopLock = Any()
        private val providerObserver = ProviderObserver(context.contentResolver, uri) {
            idleVerified = false
            checkedBeforeSleep = false
            dirtyPaths.markSafRoot()
            // Do not let notifications from a failed staged write create a retry loop.
            if (!failed) scheduler?.requestReconcile()
        }
        private val forwardedObserver = ForwardedTreeObserver(
            root = forwardedDir,
            onChangeHint = { path ->
                idleVerified = false
                checkedBeforeSleep = false
                dirtyPaths.markForwardedPath(path)
                if (!failed) scheduler?.requestReconcile()
            },
        )
        @Volatile
        private var scheduler: ReconcileScheduler? = null

        /**
         * Flipped to false by [stop]; a pass that is already running consults it
         * before persisting the snapshot or nudging the core, so a stopped bridge
         * can never undo unregister's state cleanup.
         */
        @Volatile
        var active = true

        fun start(initial: Boolean = false) {
            synchronized(startStopLock) {
                if (!active || scheduler != null) {
                    return
                }
                if (!validMirror(folderPath)) {
                    failed = true
                    return
                }
                forwardedDir.mkdirs()
                try {
                    providerObserver.start()
                } catch (e: Exception) {
                    // A provider may reject observer registration. The scheduler still starts
                    // and the periodic full reconciliation remains sufficient for correctness.
                    Log.w(TAG, "Provider observer unavailable, using scheduled checks")
                }
                forwardedObserver.start()
                val newScheduler = ReconcileScheduler(
                    scope = scope,
                    reconcile = { full ->
                        forwardPass(full)
                        if (emptySafScans == 1) {
                            // A provider may briefly expose an empty tree while loading.
                            // The startup/idle barrier must include the confirmation pass.
                            delay(EMPTY_CONFIRM_MS)
                            forwardPass(full = true)
                        }
                    },
                    onFailure = { e ->
                        failed = true
                        Log.w(TAG, "Reconcile failed generation=$generation kind=${e.javaClass.simpleName}")
                    },
                )
                scheduler = newScheduler
                val initialPass = !sleeping || initial || recovery.contains(stateKey) ||
                    !prefs.contains(SharedPreferencesSnapshotStore.STATE_PREFIX + stateKey)
                newScheduler.start(sleeping, initialPass)
            }
        }

        fun setSleeping(value: Boolean, catchUp: Boolean) {
            val current = scheduler ?: return
            current.setSleeping(value, catchUp)
            if (value) {
                if (checkedBeforeSleep && !current.busy && !failed) {
                    recovery.edit().remove(stateKey).apply()
                } else {
                    // A forced stop or lost network cannot wait for provider I/O. Finish
                    // locally without requesting another core for mirror -> provider work.
                    current.requestReconcile(full = true)
                }
            }
        }

        suspend fun awaitVerification(starting: Boolean): Boolean {
            idleVerified = false
            val current = scheduler ?: return false
            if (timedOut && current.busy) return false
            val result = withTimeoutOrNull(CHECK_TIMEOUT_MS) { current.awaitFullPass() }
            if (result == null) {
                timedOut = true
                failed = true
                Log.w(TAG, "Provider check timed out generation=$generation")
                return false
            }
            if (!isCurrent(this) || !result || !verified || failed) {
                return false
            }
            if (starting) {
                val identity = directoryIdentity(folderPath) ?: return false
                val folder = configuredFolder(folderPath)
                synchronized(lifecycleLock) {
                    if (!isCurrentLocked(this)) return false
                    if (!rememberSession(folderPath, stateKey, uri.toString(), identity, folder)) {
                        failed = true
                        return false
                    }
                }
            } else if (!current.busy) idleVerified = true
            // Forwarding a provider edit during the startup pass can itself queue
            // a FileObserver hint. Fold that into this session and recheck at idle.
            return starting || !current.busy
        }

        fun stop() {
            val currentScheduler: ReconcileScheduler?
            synchronized(startStopLock) {
                // Cooperative: a blocking provider/file operation already in progress may
                // finish, but generation checks prevent it from committing state afterwards.
                active = false
                generationGate.invalidate()
                currentScheduler = scheduler
                scheduler = null
            }
            providerObserver.stop()
            forwardedObserver.stop()
            currentScheduler?.stop()
        }

        suspend fun forwardPass(full: Boolean) = withContext(io) {
            val lease = operations.readLock()
            lease.lock()
            idleVerified = false
            val requested = dirtyPaths.take()
            try {
                if (!isCurrent(this@Bridge)) {
                    // Stopped between the last poll iteration and this one.
                    return@withContext
                }
                if (!hasUsableGrant(uri) || !validMirror(folderPath) || !forwardedDir.isDirectory) {
                    throw IOException("SAF grant or mirror unavailable")
                }
                val identity = directoryIdentity(folderPath) ?: throw IOException("Mirror unavailable")
                val folder = configuredFolder(folderPath)
                val marker = folder?.marker ?: Constants.FILENAME_STFOLDER
                val sentinel = markerIdentity(folderPath, marker)
                if (mirrorIdentity != null && identity != mirrorIdentity ||
                    !boundToMirror(folderPath, stateKey, uri.toString(), folder)) {
                    throw IOException("Unverified mirror identity")
                }
                mirrorIdentity = identity
                activeMarker = marker
                markerToken = sentinel
                val forceFull = full || requested.full || validateBaseline || providerFirstBootstrap || failed
                val last = loadState(stateKey)
                if (last.keys.any { !safeRelativePath(it) }) throw IOException("Invalid snapshot path")
                val requestedScopes = if (forceFull) {
                    listOf("")
                } else {
                    coalesceScopes(requested.roots)
                }
                if (requestedScopes.isEmpty()) {
                    return@withContext
                }

                val scans = try {
                    scanScopes(requestedScopes, last)
                } catch (e: IOException) {
                    if (requestedScopes.size == 1 && requestedScopes[0].isEmpty()) {
                        throw e
                    }
                    // A subtree may have been created/deleted between the observer event and
                    // this scan. Re-read the root rather than guessing that the subtree is empty.
                    Log.i(TAG, "forwardPass: generation=$generation Subtree scan unavailable, retrying full scan")
                    scanScopes(listOf(""), last)
                }
                if (!isCurrent(this@Bridge)) {
                    return@withContext
                }
                if (!hasUsableGrant(uri) || directoryIdentity(folderPath) != identity ||
                    markerIdentity(folderPath, marker) != sentinel) {
                    throw IOException("Grant or mirror changed during scan")
                }
                if (validateBaseline) {
                    val local = scans.single().forwarded
                    if (last.keys.any { it !in local } && !recovering(folderPath, stateKey)) {
                        if (recovery.contains(stateKey) || local.keys.any { it !in last }) {
                            throw IOException("Unverified mirror deletion")
                        }
                        providerFirstBootstrap = true
                    }
                    validateBaseline = false
                }

                // A transient empty cursor needs a retry. Repeating the same empty
                // observation still cannot prove a destructive whole-tree deletion.
                val providerLooksEmpty = scans.any { scan ->
                    scan.saf.isEmpty() && (
                        entriesInScope(last, scan.scope).isNotEmpty() ||
                            (providerFirstBootstrap && scan.forwarded.isNotEmpty())
                        )
                }
                if (providerLooksEmpty) {
                    if (providerFirstBootstrap && scans.any { it.forwarded.isNotEmpty() }) {
                        throw IOException("Unverified empty provider at bootstrap")
                    }
                    emptySafScans++
                    if (emptySafScans < 2) {
                        dirtyPaths.restore(requested.copy(full = true))
                        Log.w(TAG, "Confirming unexpected empty provider generation=$generation")
                        return@withContext
                    }
                }
                emptySafScans = 0

                val updated = LinkedHashMap(last)
                var appliedForwardedAny = false
                var complete = true
                var hasWork = false
                val summaries = ArrayList<String>()
                for (scan in scans) {
                    if (!isCurrent(this@Bridge)) {
                        return@withContext
                    }
                    val lastScope = entriesInScope(last, scan.scope)
                    // A reauthorization, fresh install, or stale baseline must restore provider
                    // content first. Treat the currently forwarded tree as the comparison
                    // baseline for this bootstrap pass, so stale forwarded files cannot win a
                    // conflict against the freshly authorized provider tree.
                    val mergeBaseline = if (providerFirstBootstrap) {
                        scan.forwarded
                    } else {
                        lastScope
                    }
                    val plan = MirrorMerge.plan(scan.saf, scan.forwarded, mergeBaseline)
                    if (scan.saf.isEmpty() && plan.deleteInForwarded.isNotEmpty()) {
                        throw IOException("Provider unexpectedly empty")
                    }
                    if (sentinel == null && (plan.deleteInSaf.isNotEmpty() || plan.deleteInForwarded.isNotEmpty())) {
                        throw IOException("Missing marker for deletion")
                    }
                    if (plan.deleteInForwarded.any { marker == it || marker.startsWith("$it/") } ||
                        plan.deleteInSaf.any { marker == it || marker.startsWith("$it/") }) {
                        throw IOException("Refusing to delete a configured marker")
                    }
                    if (plan.hasWork() || !sleeping && forceFull) {
                        synchronized(lifecycleLock) {
                            if (!isCurrentLocked(this@Bridge)) return@withContext
                            if (!rememberSession(folderPath, stateKey, uri.toString(), identity, folder)) {
                                throw IOException("Cannot persist pending mirror session")
                            }
                        }
                    }
                    val appliedFwd = applyToForwardedDir(plan, tree)
                    val verifiedUploads = HashMap<String, NodeInfo>()
                    val appliedSaf = applyToSaf(plan, verifiedUploads)
                    if (!plan.fullyApplied(appliedFwd, appliedSaf)) complete = false
                    val verified = MirrorMerge.verifiedResult(
                        plan, appliedFwd, appliedSaf, mergeBaseline, verifiedUploads
                    )
                    replaceScope(updated, scan.scope, verified)
                    appliedForwardedAny = appliedForwardedAny || appliedFwd.isNotEmpty()
                    hasWork = hasWork || plan.hasWork()
                    if (plan.hasWork()) {
                        summaries.add(plan.summary())
                    }
                }
                // Only operations that actually succeeded advance the snapshot;
                // failures are retried next pass (see MirrorMerge.verifiedResult).
                // Never persist when the bridge was stopped mid-pass (folder
                // removed): writing now would resurrect the snapshot that
                // unregister just cleared and turn the next re-add into a
                // provider-wide deletion.
                if (!isCurrent(this@Bridge)) {
                    Log.i(TAG, "forwardPass: generation=$generation Bridge stopped mid-pass, not persisting state")
                    return@withContext
                }
                if (!hasUsableGrant(uri) || directoryIdentity(folderPath) != identity ||
                    markerIdentity(folderPath, marker) != sentinel) {
                    throw IOException("Grant or mirror changed during write")
                }
                val committed = synchronized(lifecycleLock) {
                    if (!isCurrentLocked(this@Bridge)) {
                        false
                    } else {
                        generationGate.commitIfCurrent(generation) {
                            if (last != updated || !prefs.contains(SharedPreferencesSnapshotStore.STATE_PREFIX + stateKey)) {
                                saveState(stateKey, updated)
                            }
                            providerFirstBootstrap = false
                            if (hasWork) revisions.incrementAndGet()
                            if (complete) {
                                verified = true
                                failed = false
                                timedOut = false
                                if (sleeping && forceFull) recovery.edit().remove(stateKey).apply()
                            }
                        }
                    }
                }
                if (!committed) {
                    Log.i(TAG, "forwardPass: generation=$generation Generation invalid before commit")
                    return@withContext
                }
                if (hasWork) {
                    Log.i(TAG, "Reconciled generation=$generation ${summaries.joinToString("; ")}")
                }
                // The core cannot be assumed to observe the app-private working tree. Nudge it
                // after a committed forwarded change instead of waiting for its scan interval.
                if (appliedForwardedAny) synchronized(lifecycleLock) {
                    if (isCurrentLocked(this@Bridge)) onForwardedDirChanged?.invoke(folderPath)
                }
                if (!complete) throw IOException("Unverified SAF operations remain")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(this@Bridge)) {
                    // An unknown scan or apply failure leaves the invalidation pending. The
                    // periodic full fallback will retry even if the provider sends no event.
                    emptySafScans = 0
                    dirtyPaths.restore(requested.copy(full = true))
                }
                throw e
            } finally {
                lease.unlock()
            }
        }

        private fun scanScopes(
            scopes: List<String>,
            last: Map<String, NodeInfo>,
        ): List<ScopeScan> {
            val full = "" in scopes
            if (full) fullScans.incrementAndGet() else scopedScans.incrementAndGet()
            return scopes.map { scope ->
                val safMetadata = if (scope.isEmpty()) tree.scan() else tree.scanSubtree(scope)
                if (safMetadata.keys.any { !safeRelativePath(it) }) throw IOException("Unsafe provider path")
                val forwardedMetadata = scanForwardedSubtree(forwardedDir, scope)
                if (forwardedMetadata.keys.any { !safeRelativePath(it) }) throw IOException("Unsafe mirror path")
                val (saf, forwarded) = addContentHashes(safMetadata, forwardedMetadata, last)
                ScopeScan(scope, saf, forwarded)
            }.also {
                if (full || scopedScans.get() % 32L == 0L) {
                    Log.i(TAG, "metrics full=${fullScans.get()} scoped=${scopedScans.get()} hashes=${ContentHasher.count}")
                }
            }
        }

        private fun addContentHashes(
            safMetadata: Map<String, NodeInfo>,
            forwardedMetadata: Map<String, NodeInfo>,
            last: Map<String, NodeInfo>,
        ): Pair<Map<String, NodeInfo>, Map<String, NodeInfo>> {
            val saf = LinkedHashMap(safMetadata)
            val forwarded = LinkedHashMap(forwardedMetadata)
            val paths = saf.keys + forwarded.keys + last.keys
            val pathsWithStructuralConflict = LinkedHashSet<String>()
            for (path in paths) {
                val safNode = saf[path]
                val forwardedNode = forwarded[path]
                val hasDirectorySide = safNode?.isDir == true || forwardedNode?.isDir == true
                val hasOtherShape = safNode?.isDir != true || forwardedNode?.isDir != true
                val replacingKnownDirectory = last[path]?.isDir == true
                val competingCurrentTypes = safNode != null && forwardedNode != null &&
                    safNode.isDir != forwardedNode.isDir
                if (hasDirectorySide && hasOtherShape &&
                    (replacingKnownDirectory || competingCurrentTypes)
                ) {
                    pathsWithStructuralConflict.add(path)
                }
            }
            for (path in paths) {
                val safNode = saf[path]
                val forwardedNode = forwarded[path]
                val baseline = last[path]
                val mustHashForTreeConflict = pathsWithStructuralConflict.any {
                    path == it || path.startsWith("$it/")
                }
                if (!mustHashForTreeConflict &&
                    !needsContentHash(safNode, baseline) &&
                    !needsContentHash(forwardedNode, baseline)
                ) {
                    continue
                }
                if (safNode?.isDir == false && safNode.contentHash == null) {
                    val hash = tree.contentHash(path)
                        ?: throw IOException("Provider content unavailable for hashing: $path")
                    saf[path] = safNode.copy(contentHash = hash)
                }
                if (forwardedNode?.isDir == false && forwardedNode.contentHash == null) {
                    forwarded[path] = forwardedNode.copy(
                        contentHash = ContentHasher.sha256(File(forwardedDir, path))
                    )
                }
            }
            return saf to forwarded
        }

        private fun needsContentHash(
            current: NodeInfo?,
            baseline: NodeInfo?,
        ): Boolean {
            if (current?.isDir != false) {
                return false
            }
            // A persisted hash is meaningful only when this scan compares the same kind of
            // evidence. Re-hash files whose baseline has a hash; otherwise an unknown current
            // hash must fall back to metadata rather than being treated as a content change.
            if (baseline?.contentHash != null) {
                return current.contentHash == null
            }
            if (baseline == null) {
                return current.mtime == 0L
            }
            return !baseline.isDir && current.size == baseline.size &&
                (current.mtime == 0L || baseline.mtime == 0L)
        }

        private fun coalesceScopes(scopes: Set<String>): List<String> {
            val result = ArrayList<String>()
            for (scope in scopes.sortedWith(compareBy({ it.count { ch -> ch == '/' } }, { it }))) {
                if (result.any { it.isEmpty() || scope == it || scope.startsWith("$it/") }) {
                    continue
                }
                result.removeAll { it.startsWith("$scope/") }
                result.add(scope)
            }
            return result
        }

        private fun entriesInScope(
            entries: Map<String, NodeInfo>,
            scope: String,
        ): Map<String, NodeInfo> {
            if (scope.isEmpty()) {
                return entries
            }
            return entries.filterKeys { it == scope || it.startsWith("$scope/") }
        }

        private fun replaceScope(
            target: MutableMap<String, NodeInfo>,
            scope: String,
            replacement: Map<String, NodeInfo>,
        ) {
            if (scope.isEmpty()) {
                target.clear()
            } else {
                target.keys.removeAll { it == scope || it.startsWith("$scope/") }
            }
            target.putAll(replacement)
        }

        /**
         * Applies the provider->forwarded-dir part of [plan]; paths in the returned
         * set reached the target state and may advance the snapshot. Plan paths are
         * RELATIVE to the forwarded dir.
         */
        private fun applyToForwardedDir(plan: MirrorMerge.Plan, tree: SafTree): Set<String> {
            val applied = HashSet<String>()
            for (path in plan.deleteInForwarded) {
                if (!isCurrent(this@Bridge)) {
                    return applied
                }
                if (deleteForwardedNode(path, plan.forwardedAtScan[path])) {
                    applied.add(path)
                } else {
                    Log.w(TAG, "applyToForwardedDir: Failed to delete")
                }
            }
            for (path in plan.makeDirsInForwarded) {
                if (!isCurrent(this@Bridge)) {
                    return applied
                }
                if (createForwardedDirectory(path, plan.forwardedAtScan[path])) {
                    applied.add(path)
                } else {
                    Log.w(TAG, "applyToForwardedDir: Failed to create dir")
                }
            }
            for ((path, info) in plan.copyToForwarded) {
                if (!isCurrent(this@Bridge)) {
                    break
                }
                val target = checkedChild(path)
                if (!AtomicFileCopy.copy(
                        openInput = { tree.open(path) },
                        target = target,
                        expectedSize = info.size,
                        expectedHash = info.contentHash,
                        expectedMtime = info.mtime,
                        expectedTargetKnown = true,
                        expectedTarget = plan.forwardedAtScan[path],
                        backupDir = File(bridgeRoot, stateKey + ".replace-backups"),
                        beforeReplace = { checkedChild(path) },
                    )
                ) {
                    Log.w(TAG, "applyToForwardedDir: Failed to safely forward")
                    continue
                }
                applied.add(path)
            }
            return applied
        }

        private fun deleteForwardedNode(path: String, expected: NodeInfo?): Boolean {
            val target = checkedChild(path)
            if (!target.exists()) return expected == null
            if (!matchesForwardedNode(target, expected)) return false
            if (target.isDirectory) {
                val children = target.listFiles() ?: return false
                if (children.isNotEmpty()) {
                    // Internal markers are intentionally omitted from snapshots. Remove only
                    // those after moving the directory out of the synced tree; if a concurrent
                    // user child appeared, restore the directory and leave it untouched.
                    if (children.any { !isDisposableBridgeMetadata(it.name) }) return false
                    val backup = File(
                        bridgeRoot,
                        "${stateKey}.delete-${java.util.UUID.randomUUID()}",
                    )
                    if (!target.renameTo(backup)) return false
                    val movedChildren = backup.listFiles() ?: run {
                        backup.renameTo(target)
                        return false
                    }
                    if (movedChildren.any { !isDisposableBridgeMetadata(it.name) }) {
                        backup.renameTo(target)
                        return false
                    }
                    if (!backup.deleteRecursively()) {
                        backup.renameTo(target)
                        return false
                    }
                    return true
                }
            }
            return checkedChild(path).delete()
        }

        private fun createForwardedDirectory(path: String, expected: NodeInfo?): Boolean {
            val target = checkedChild(path)
            if (target.isDirectory) return expected?.isDir != false
            val parent = target.parentFile ?: return false
            if (!parent.isDirectory && !parent.mkdirs()) return false
            if (!target.exists()) return target.mkdir() || target.isDirectory
            if (expected?.isDir != false || !matchesForwardedNode(target, expected)) return false

            val backup = File(bridgeRoot, "${stateKey}.replace-${java.util.UUID.randomUUID()}")
            if (!target.renameTo(backup)) return false
            if (!target.mkdir()) {
                backup.renameTo(target)
                return false
            }
            // Keep the old file outside the synced tree if removal fails; never recursively
            // delete data that changed after the scan.
            backup.delete()
            return true
        }

        private fun matchesForwardedNode(target: File, expected: NodeInfo?): Boolean {
            if (expected == null || !target.exists() || target.isDirectory != expected.isDir) {
                return false
            }
            if (expected.isDir) {
                return true
            }
            if (target.length() != expected.size) return false
            if (expected.contentHash != null) {
                return ContentHasher.sha256(target) == expected.contentHash
            }
            return expected.mtime == 0L || target.lastModified() == 0L ||
                target.lastModified() == expected.mtime
        }

        /**
         * Applies the forwarded-dir->provider part of [plan]; paths in the returned
         * set reached the target state on the provider side.
         */
        private fun applyToSaf(
            plan: MirrorMerge.Plan,
            verifiedUploads: MutableMap<String, NodeInfo>,
        ): Set<String> {
            val applied = HashSet<String>()
            for (path in plan.deleteInSaf) {
                if (!isCurrent(this@Bridge)) {
                    return applied
                }
                if (canMutate() && tree.delete(path, plan.safAtScan[path])) {
                    applied.add(path)
                } else {
                    Log.w(TAG, "applyToSaf: Failed to delete")
                }
            }
            for (path in plan.makeDirsInSaf) {
                if (!isCurrent(this@Bridge)) {
                    return applied
                }
                if (canMutate() && tree.createDir(path, plan.safAtScan[path])) {
                    applied.add(path)
                } else {
                    Log.w(TAG, "applyToSaf: Failed to create dir")
                }
            }
            for (path in plan.copyToSaf) {
                if (!isCurrent(this@Bridge)) {
                    return applied
                }
                val source = checkedChild(path)
                if (!source.isFile) {
                    continue
                }
                try {
                    val sourceInfo = plan.forwardedAtScan[path] ?: continue
                    val verifiedSourceInfo = if (sourceInfo.contentHash != null) {
                        sourceInfo
                    } else {
                        sourceInfo.copy(contentHash = ContentHasher.sha256(source))
                    }
                    source.inputStream().use { input ->
                        if (tree.writeFile(
                                path,
                                input,
                                verifiedSourceInfo,
                                plan.safAtScan[path],
                            )
                        ) {
                            // Provider mtimes are unknown after a write. Retain the verified hash
                            // so an immediate, equal-length edit is visible on the very next pass.
                            verifiedUploads[path] = verifiedSourceInfo.copy(mtime = 0L)
                            applied.add(path)
                        } else {
                            Log.w(TAG, "applyToSaf: Failed to write")
                        }
                    }
                } catch (e: IOException) {
                    Log.w(TAG, "applyToSaf: Failed to forward")
                }
            }
            return applied
        }
    }
}


/**
 * Pure three-way merge between the provider tree ("saf") and the forwarded dir
 * ("fwd") against the last-forwarded snapshot ("last"). No Android dependencies,
 * so it can be unit-tested directly.
 *
 * Per-path decision:
 *  - changed on one side only  -> apply that side to the other;
 *  - deleted on one side only  -> propagate the deletion;
 *  - changed/deleted on both   -> the forwarded-dir side wins (its content is what
 *    the core already propagated).
 * Structural conflicts are tree-aware: when one side has a file and the other a directory,
 * a directory subtree with changed descendants wins over replacing it with the competing file.
 * A deleted provider parent is recreated when a changed forwarded descendant still needs to be
 * copied; unchanged descendants can still be deleted. This keeps copy sources alive until use.
 */
internal object MirrorMerge {

    class Plan(
        val deleteInForwarded: List<String>,
        val makeDirsInForwarded: List<String>,
        val copyToForwarded: List<Pair<String, SafBridge.NodeInfo>>,
        val deleteInSaf: List<String>,
        val makeDirsInSaf: List<String>,
        val copyToSaf: List<String>,
        val result: Map<String, SafBridge.NodeInfo>,
        val confirmedAbsent: Set<String>,
        val safAtScan: Map<String, SafBridge.NodeInfo>,
        val forwardedAtScan: Map<String, SafBridge.NodeInfo>,
    ) {
        fun hasWork(): Boolean {
            return deleteInForwarded.isNotEmpty() || makeDirsInForwarded.isNotEmpty() ||
                copyToForwarded.isNotEmpty() || deleteInSaf.isNotEmpty() ||
                makeDirsInSaf.isNotEmpty() || copyToSaf.isNotEmpty()
        }

        fun fullyApplied(forwarded: Set<String>, provider: Set<String>): Boolean =
            forwarded.containsAll(deleteInForwarded) && forwarded.containsAll(makeDirsInForwarded) &&
                copyToForwarded.all { it.first in forwarded } && provider.containsAll(deleteInSaf) &&
                provider.containsAll(makeDirsInSaf) && provider.containsAll(copyToSaf)

        fun summary(): String {
            return "toFwd[-%d +dirs %d +files %d] toSaf[-%d +dirs %d +files %d]".format(
                deleteInForwarded.size, makeDirsInForwarded.size, copyToForwarded.size,
                deleteInSaf.size, makeDirsInSaf.size, copyToSaf.size
            )
        }
    }

    /**
     * Applies only verified operations to the previous baseline. In particular, a failed delete
     * must retain the old baseline entry; dropping it would make the next pass interpret the
     * still-present file as a new change on the other side and could restore stale data.
     */
    fun verifiedResult(
        plan: Plan,
        appliedFwd: Set<String>,
        appliedSaf: Set<String>
    ): Map<String, SafBridge.NodeInfo> {
        // Keep the original helper contract for pure callers that do not provide a baseline.
        // The bridge always uses the overload below so failed deletes retain their baseline.
        return verifiedResult(plan, appliedFwd, appliedSaf, emptyMap())
    }

    fun verifiedResult(
        plan: Plan,
        appliedFwd: Set<String>,
        appliedSaf: Set<String>,
        baseline: Map<String, SafBridge.NodeInfo>,
        verifiedUploads: Map<String, SafBridge.NodeInfo> = emptyMap(),
    ): Map<String, SafBridge.NodeInfo> {
        val touchedFwd = (plan.deleteInForwarded + plan.makeDirsInForwarded +
            plan.copyToForwarded.map { it.first }).toSet()
        val touchedSaf = (plan.deleteInSaf + plan.makeDirsInSaf + plan.copyToSaf).toSet()
        val touched = touchedFwd + touchedSaf
        val result = LinkedHashMap(baseline)
        plan.confirmedAbsent.forEach(result::remove)

        // Unchanged paths and successfully represented targets can be copied directly. Touched
        // paths are applied below so failures can keep their baseline entry.
        for ((path, target) in plan.result) {
            if (path !in touched) {
                result[path] = target
            }
        }

        for (path in touched) {
            if ((!touchedFwd.contains(path) || appliedFwd.contains(path)) &&
                (!touchedSaf.contains(path) || appliedSaf.contains(path))
            ) {
                val target = verifiedUploads[path] ?: plan.result[path]
                if (target == null) {
                    result.remove(path)
                } else {
                    result[path] = target
                }
            }
        }
        return result
    }

    private fun depth(path: String): Int = path.count { it == '/' }

    /**
         * Node equality: directories compare by type only (dir mtimes are not preserved
         * across providers); files use a content hash when one is available, otherwise compare
         * size and mtime while tolerating a missing (zero) mtime.
     */
    private fun sameNode(a: SafBridge.NodeInfo?, b: SafBridge.NodeInfo?): Boolean {
        if (a == null || b == null) {
            return a === b
        }
        if (a.isDir != b.isDir) {
            return false
        }
        if (a.isDir) {
            return true
        }
        if (a.contentHash != null && b.contentHash != null) {
            return a.size == b.size && a.contentHash == b.contentHash
        }
        // A missing hash is unknown, not proof of different content. The bridge hashes current
        // files whenever the baseline carries a hash; this metadata fallback keeps legacy or
        // temporarily unhashable snapshots from manufacturing a two-sided conflict.
        return a.size == b.size &&
            (a.mtime == b.mtime || a.mtime == 0L || b.mtime == 0L)
    }

    fun plan(
        saf: Map<String, SafBridge.NodeInfo>,
        fwd: Map<String, SafBridge.NodeInfo>,
        last: Map<String, SafBridge.NodeInfo>
    ): Plan {
        val allPaths = (saf.keys + fwd.keys + last.keys).distinct()
            .sortedWith(compareBy({ depth(it) }, { it }))

        val deleteInForwarded = ArrayList<String>()
        val makeDirsInForwarded = ArrayList<String>()
        val copyToForwarded = ArrayList<Pair<String, SafBridge.NodeInfo>>()
        val deleteInSaf = ArrayList<String>()
        val makeDirsInSaf = ArrayList<String>()
        val copyToSaf = ArrayList<String>()
        val result = LinkedHashMap<String, SafBridge.NodeInfo>()
        val confirmedAbsent = LinkedHashSet<String>()

        // A file/directory replacement at a path can hide concurrent edits below that path.
        // If the directory side has diverged descendants, keep that whole subtree and replace
        // the competing file with a directory. This preserves the edited source instead of
        // deleting it as a side effect of replacing the parent node.
        val structuralWinners = ArrayList<Pair<String, Boolean>>() // path -> provider(SAF) wins
        for (path in allPaths) {
            val s = saf[path] ?: continue
            val f = fwd[path] ?: continue
            if (s.isDir == f.isDir) continue
            val directoryIsSaf = s.isDir
            val directoryTree = if (directoryIsSaf) saf else fwd
            val changedDescendant = (directoryTree.keys + last.keys).any { child ->
                child.startsWith("$path/") &&
                    !sameNode(directoryTree[child], last[child])
            }
            if (changedDescendant && structuralWinners.none { path.startsWith("${it.first}/") }) {
                structuralWinners.add(path to directoryIsSaf)
            }
        }
        structuralWinners.sortBy { depth(it.first) }

        // Actions are driven by WHICH side changed, never by comparing the two
        // current sides (their mtimes can legitimately differ; provider mtimes are
        // unreliable). When pushing to the provider we cannot know the resulting
        // provider mtime, so the snapshot records 0 for pushed files - the tolerant
        // comparison then treats any provider mtime as "unchanged" on the next pass.
        for (path in allPaths) {
            val s = saf[path]
            val f = fwd[path]
            val l = last[path]

            if (s == null && f == null) {
                if (l != null) confirmedAbsent.add(path)
                continue
            }

            val structural = structuralWinners.firstOrNull {
                path == it.first || path.startsWith("${it.first}/")
            }
            if (structural != null) {
                val root = structural.first
                val providerWins = structural.second
                if (path == root) {
                    if (providerWins) {
                        makeDirsInForwarded.add(root)
                        result[root] = s!!.copy(isDir = true, size = 0, mtime = 0)
                    } else {
                        makeDirsInSaf.add(root)
                        result[root] = SafBridge.NodeInfo(isDir = true)
                    }
                    val source = if (providerWins) saf else fwd
                    for ((child, node) in source.entries
                        .filter { it.key.startsWith("$root/") }
                        .sortedWith(compareBy({ depth(it.key) }, { it.key }))) {
                        if (providerWins) {
                            if (node.isDir) {
                                makeDirsInForwarded.add(child)
                                result[child] = node
                            } else {
                                copyToForwarded.add(child to node)
                                result[child] = node
                            }
                        } else {
                            if (node.isDir) {
                                makeDirsInSaf.add(child)
                                result[child] = node
                            } else {
                                copyToSaf.add(child)
                                result[child] = SafBridge.NodeInfo(
                                    isDir = false,
                                    size = node.size,
                                    contentHash = node.contentHash,
                                )
                            }
                        }
                    }
                }
                continue
            }

            val safChanged = !sameNode(s, l)
            val fwdChanged = !sameNode(f, l)

            when {
                !safChanged && !fwdChanged -> {
                    if (s != null) {
                        result[path] = if (!s.isDir && s.contentHash == null && l?.contentHash != null) {
                            s.copy(contentHash = l.contentHash)
                        } else {
                            s
                        }
                    }
                }
                safChanged && !fwdChanged -> {
                    // Provider side is the source of truth: bring the forwarded dir over.
                    when {
                        s == null -> deleteInForwarded.add(path)
                        s.isDir -> makeDirsInForwarded.add(path)
                        else -> copyToForwarded.add(path to s)
                    }
                    if (s != null) {
                        result[path] = s
                    }
                }
                !safChanged && fwdChanged -> {
                    // Forwarded dir changed (core synced it): push to the provider.
                    if (f == null) {
                        deleteInSaf.add(path)
                    } else if (f.isDir) {
                        makeDirsInSaf.add(path)
                        result[path] = f
                    } else {
                        copyToSaf.add(path)
                        result[path] = SafBridge.NodeInfo(
                            isDir = false,
                            size = f.size,
                            contentHash = f.contentHash,
                        )
                    }
                }
                else -> {
                    // Both sides differ from the snapshot: forwarded dir wins.
                    if (f == null) {
                        deleteInSaf.add(path)
                    } else if (f.isDir) {
                        makeDirsInSaf.add(path)
                        result[path] = f
                    } else {
                        copyToSaf.add(path)
                        result[path] = SafBridge.NodeInfo(
                            isDir = false,
                            size = f.size,
                            contentHash = f.contentHash,
                        )
                    }
                }
            }
        }

        // If the provider removed a directory while the forwarded side changed one of its
        // descendants, the descendant is still a required copy source. Keep the forwarded
        // directory and recreate the provider parent before its child writes; never recursively
        // delete the parent first.
        val neededSourcePaths = copyToSaf + makeDirsInSaf
        for (parent in deleteInForwarded.toList()) {
            val descendantsNeedForwarded = neededSourcePaths.any {
                it.startsWith("$parent/")
            }
            if (!descendantsNeedForwarded) continue
            deleteInForwarded.remove(parent)
            if (fwd[parent]?.isDir == true && saf[parent] == null) {
                makeDirsInSaf.add(parent)
                result[parent] = fwd.getValue(parent)
            }
        }

        return Plan(
            deleteInForwarded = deleteInForwarded.sortedByDescending { depth(it) },
            makeDirsInForwarded = makeDirsInForwarded,
            copyToForwarded = copyToForwarded,
            deleteInSaf = deleteInSaf.sortedByDescending { depth(it) },
            makeDirsInSaf = makeDirsInSaf,
            copyToSaf = copyToSaf,
            result = result,
            confirmedAbsent = confirmedAbsent,
            safAtScan = saf,
            forwardedAtScan = fwd,
        )
    }
}

/**
 * Read/write abstraction over a SAF tree, so the forwarding engine can be tested
 * without Android. Paths are '/'-joined names relative to the tree root.
 */
internal interface SafTree {

    /**
     * Recursive listing. Dirs are normalized to NodeInfo(isDir=true); files carry
     * size/mtime. Throws on provider failures so callers skip the pass instead of
     * misreading a transient error as "everything was deleted".
     */
    fun scan(): Map<String, SafBridge.NodeInfo>

    /**
     * Scans one directory subtree. Implementations may use a full scan as a conservative
     * fallback, but must throw on provider uncertainty rather than return an empty map.
     */
    fun scanSubtree(path: String): Map<String, SafBridge.NodeInfo> {
        if (path.isEmpty()) {
            return scan()
        }
        return scan().filterKeys { it == path || it.startsWith("$path/") }
    }

    /** Opens the file at [path] for reading, or null if unavailable. */
    fun open(path: String): InputStream?

    /** Computes a streaming hash for [path], or null when the provider cannot open it. */
    fun contentHash(path: String): String? {
        return open(path)?.use(ContentHasher::sha256)
    }

    /** Creates the directory at [path] including parents; true on success. */
    fun createDir(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean

    /** Stages, verifies, and then replaces the target file; sourceInfo includes expected bytes. */
    fun writeFile(
        path: String,
        data: InputStream,
        sourceInfo: SafBridge.NodeInfo,
        expectedTarget: SafBridge.NodeInfo?,
    ): Boolean

    /** Deletes only the scanned node; directories must already be empty. */
    fun delete(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean
}

/**
 * [SafTree] backed by a DocumentsProvider tree via [DocumentFile]. Provider calls
 * are not cached: forwarded trees are small (config/data files) and correctness
 * beats speed here.
 */
internal class DocumentFileSafTree(private val context: Context, treeUri: Uri) : SafTree {
    internal var canCommit: () -> Boolean = { true }

    companion object {

        private const val TAG = "SafBridge"
    }

    private val root: DocumentFile? = DocumentFile.fromTreeUri(context, treeUri)

    private fun resolve(path: String): DocumentFile? {
        var dir = root ?: return null
        var node: DocumentFile? = null
        for (segment in path.split('/')) {
            node = dir.findFile(segment) ?: return null
            dir = node
        }
        return node
    }

    private fun resolveParent(path: String): DocumentFile? {
        val index = path.lastIndexOf('/')
        return if (index <= 0) {
            root
        } else {
            resolve(path.substring(0, index))
        }
    }

    private fun ensureDir(path: String): DocumentFile? {
        var dir = root ?: return null
        for (segment in path.split('/')) {
            val existing = dir.findFile(segment)
            dir = when {
                existing != null && existing.isDirectory -> existing
                existing == null && canCommit() -> dir.createDirectory(segment) ?: return null
                else -> return null // A file blocks the directory we need.
            } ?: return null
        }
        return dir
    }

    override fun scan(): Map<String, SafBridge.NodeInfo> = scanSubtree("")

    override fun scanSubtree(path: String): Map<String, SafBridge.NodeInfo> {
        val rootNode = if (path.isEmpty()) {
            root ?: throw IOException("Tree uri unavailable")
        } else {
            resolve(path) ?: throw IOException("Provider subtree unavailable for $path")
        }
        if (!rootNode.isDirectory) {
            throw IOException("Provider subtree is not a directory: $path")
        }
        val result = LinkedHashMap<String, SafBridge.NodeInfo>()
        if (path.isNotEmpty()) {
            result[path] = SafBridge.NodeInfo(isDir = true)
        }
        fun walk(dir: DocumentFile, prefix: String) {
            val expected = childCount(dir)
                ?: throw IOException("Provider query failed for ${dir.uri}")
            val children = dir.listFiles()
            if (children.size != expected) {
                // listFiles() swallows query failures into an empty array; never
                // mistake that for a genuinely emptied provider directory.
                throw IOException("Provider returned ${children.size}/$expected children for ${dir.uri}")
            }
            for (child in children) {
                val name = child.name
                    ?: throw IOException("Provider returned an unnamed document for ${child.uri}")
                if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name) {
                    throw IOException("Invalid provider document name")
                }
                if (isSyncthingInternalName(name)) {
                    continue
                }
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                if (path in result) throw IOException("Ambiguous provider document name")
                if (child.isDirectory) {
                    result[path] = SafBridge.NodeInfo(isDir = true)
                    walk(child, path)
                } else {
                    result[path] = SafBridge.NodeInfo(
                        isDir = false,
                        size = child.length(),
                        mtime = child.lastModified()
                    )
                }
            }
        }
        walk(rootNode, path)
        return result
    }

    /**
     * Row count of the directory query, or null when the query FAILED.
     * [DocumentFile.listFiles] hides query failures behind empty arrays.
     */
    private fun childCount(dir: DocumentFile): Int? {
        return try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                dir.uri, DocumentsContract.getDocumentId(dir.uri)
            )
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null
            )?.use {
                if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    it.extras.containsKey(DocumentsContract.EXTRA_ERROR)
                ) null else it.count
            }
        } catch (e: Exception) {
            Log.w(TAG, "childCount: query failed")
            null
        }
    }

    override fun open(path: String): InputStream? {
        return try {
            val node = resolve(path) ?: return null
            context.contentResolver.openInputStream(node.uri)
        } catch (e: Exception) {
            Log.w(TAG, "open: Failed to open")
            null
        }
    }

    override fun createDir(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean {
        return try {
            val parentPath = path.substringBeforeLast('/', "")
            val parent = (if (parentPath.isEmpty()) root else ensureDir(parentPath))
                ?: return false
            val name = path.substringAfterLast('/')
            val existing = parent.findFile(name)
            if (existing == null) {
                return expectedTarget == null && canCommit() && parent.createDirectory(name) != null
            }
            if (existing.isDirectory) {
                return expectedTarget?.isDir == true
            }
            if (expectedTarget?.isDir != false || !matchesObserved(existing, expectedTarget)) {
                return false
            }
            val backupName = ".syncthing.saf-bridge-${java.util.UUID.randomUUID()}"
            if (!canCommit() || !existing.renameTo(backupName)) return false
            val backup = parent.findFile(backupName)
            val created = parent.createDirectory(name)
            if (created == null) {
                backup?.renameTo(name)
                return false
            }
            backup?.delete()
            true
        } catch (e: Exception) {
            Log.w(TAG, "createDir: Failed to create")
            false
        }
    }

    override fun writeFile(
        path: String,
        data: InputStream,
        sourceInfo: SafBridge.NodeInfo,
        expectedTarget: SafBridge.NodeInfo?,
    ): Boolean {
        return try {
            val parentPath = path.substringBeforeLast('/', "")
            val parent = if (parentPath.isEmpty()) root else ensureDir(parentPath)
            val name = path.substringAfterLast('/')
            if (parent == null) {
                return false
            }
            val existing = parent.findFile(name)
            if (existing == null && expectedTarget != null) return false
            if (existing != null && !matchesObserved(existing, expectedTarget)) return false
            val extension = name.substringAfterLast('.', "")
            val mimeType = if (extension.isEmpty()) {
                "application/octet-stream"
            } else {
                FileUtils.getMimeTypeFromFileExtension(extension).ifEmpty { "application/octet-stream" }
            }
            val stagedName = ".syncthing.saf-bridge-${java.util.UUID.randomUUID()}"
            val staged = parent.createFile("application/octet-stream", stagedName) ?: return false
            var stagedInstalled = false
            try {
                context.contentResolver.openOutputStream(staged.uri)?.use { output ->
                    data.copyTo(output)
                    output.flush()
                } ?: return false
                if (staged.length() != 0L && staged.length() != sourceInfo.size) return false
                if (documentContentHash(staged) != sourceInfo.contentHash) return false
                if (!isObservedNodeStillCurrent(path, expectedTarget) || !canCommit()) return false

                var backup: DocumentFile? = null
                if (existing != null) {
                    if (existing.isDirectory && !containsOnlyInternalChildren(existing)) return false
                    val backupName = ".syncthing.saf-bridge-${java.util.UUID.randomUUID()}"
                    if (!canCommit() || !existing.renameTo(backupName)) return false
                    backup = parent.findFile(backupName)
                    if (backup == null) {
                        existing.renameTo(name)
                        return false
                    }
                    if (backup.isDirectory && !containsOnlyInternalChildren(backup)) {
                        backup.renameTo(name)
                        return false
                    }
                }

                if (!canCommit() || !staged.renameTo(name)) {
                    backup?.renameTo(name)
                    return false
                }
                stagedInstalled = true
                val installed = parent.findFile(name)
                val verified = installed != null && installed.uri == staged.uri && !installed.isDirectory &&
                    documentContentHash(installed) == sourceInfo.contentHash
                if (!verified) {
                    // A provider can pick a different name, or another writer can replace
                    // this document immediately after rename. Never unlink by name or
                    // restore over unverified content. Keep the previous copy for recovery.
                    return false
                }
                if (backup?.isDirectory == true) {
                    // Any remaining children were filtered as internal names. Clean them only
                    // after the replacement is installed; a leftover hidden backup is safer
                    // than deleting anything the provider reports as user data.
                    if (deleteInternalChildren(backup) && !backup.delete()) {
                        Log.w(TAG, "writeFile: Could not remove hidden directory backup")
                    }
                } else {
                    backup?.delete()
                }
                true
            } finally {
                if (!stagedInstalled) staged.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "writeFile: Failed to write")
            false
        }
    }

    private fun isObservedNodeStillCurrent(
        path: String,
        expected: SafBridge.NodeInfo?,
    ): Boolean {
        val current = resolve(path) ?: return expected == null
        return expected != null && matchesObserved(current, expected)
    }

    private fun matchesObserved(
        current: DocumentFile,
        expected: SafBridge.NodeInfo?,
    ): Boolean {
        if (expected == null || current.isDirectory != expected.isDir) return false
        if (expected.isDir) return true
        if (current.length() != expected.size) return false
        if (expected.contentHash != null && documentContentHash(current) != expected.contentHash) {
            return false
        }
        return expected.mtime == 0L || current.lastModified() == 0L ||
            current.lastModified() == expected.mtime || expected.contentHash != null
    }

    private fun documentContentHash(document: DocumentFile): String? {
        return context.contentResolver.openInputStream(document.uri)?.use(ContentHasher::sha256)
    }

    private fun isEmptyDirectory(document: DocumentFile): Boolean {
        return document.isDirectory && verifiedChildren(document)?.isEmpty() == true
    }

    private fun verifiedChildren(document: DocumentFile): List<DocumentFile>? {
        if (!document.isDirectory) return null
        val expectedCount = childCount(document) ?: return null
        return document.listFiles().toList().takeIf { it.size == expectedCount }
    }

    private fun containsOnlyInternalChildren(document: DocumentFile): Boolean {
        val children = verifiedChildren(document) ?: return false
        return children.all { isDisposableBridgeMetadata(it.name ?: return false) }
    }

    /** Removes a subtree already proven to be internal-only, never arbitrary provider children. */
    private fun deleteInternalChildren(document: DocumentFile): Boolean {
        val children = verifiedChildren(document) ?: return false
        for (child in children) {
            val name = child.name ?: return false
            if (!isDisposableBridgeMetadata(name)) return false
            if (child.isDirectory && !deleteInternalSubtree(child)) return false
            if (!child.delete()) return false
        }
        return isEmptyDirectory(document)
    }

    /** Descendants of an already-approved internal directory are internal by containment. */
    private fun deleteInternalSubtree(document: DocumentFile): Boolean {
        val children = verifiedChildren(document) ?: return false
        for (child in children) {
            if (child.isDirectory && !deleteInternalSubtree(child)) return false
            if (!child.delete()) return false
        }
        return isEmptyDirectory(document)
    }

    override fun delete(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean {
        return try {
            // A path absent from the scan is already deleted; accepting that no-op lets the
            // verified snapshot drop entries deleted independently on both sides.
            val document = resolve(path) ?: return expectedTarget == null
            if (!matchesObserved(document, expectedTarget)) return false
            if (!document.isDirectory || isEmptyDirectory(document)) return canCommit() && document.delete()

            // Directories can contain hidden Syncthing metadata excluded from scans. Move the
            // directory out of the visible path first, recheck its children, and delete only an
            // internal-only subtree; a concurrent user document causes restoration instead.
            if (!containsOnlyInternalChildren(document)) return false
            val parent = resolveParent(path) ?: return false
            val name = path.substringAfterLast('/')
            val backupName = ".syncthing.saf-bridge-${java.util.UUID.randomUUID()}"
            if (!canCommit() || !document.renameTo(backupName)) return false
            val backup = parent.findFile(backupName)
            if (backup == null) {
                document.renameTo(name)
                return false
            }
            if (!containsOnlyInternalChildren(backup)) {
                backup.renameTo(name)
                return false
            }
            if (!deleteInternalChildren(backup)) {
                backup.renameTo(name)
                return false
            }
            if (!backup.delete()) {
                backup.renameTo(name)
                return false
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "delete: Failed to delete")
            false
        }
    }
}
