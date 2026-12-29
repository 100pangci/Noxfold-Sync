package com.nutomic.syncthingandroid.service

import android.os.FileObserver
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A null subpath requests the containing folder. Syncthing owns ignore matching. */
internal class ScanRanges(
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private data class Hint(val wall: Long, val elapsed: Long)
    private val entries = linkedMapOf<String, MutableMap<String, Hint>>()
    val isNotEmpty get() = entries.isNotEmpty()

    // A path mentioned by LocalIndexUpdated may refer to a previous write. Only
    // trust a named update from a scan which *started* after this hint. Clocks
    // drifting apart, missing events, equal timestamps and whole-folder ranges
    // all fall back to the bounded targeted scan.
    fun indexed(folder: String, paths: Sequence<String>, scanStartedMs: Long? = null) {
        val pending = entries[folder] ?: return
        if ("" in pending || scanStartedMs == null) return
        val now = wall()
        val uptime = elapsed()
        if (scanStartedMs > now) return
        for (path in paths) {
            val hint = pending[path] ?: continue
            if (hint.wall >= scanStartedMs ||
                kotlin.math.abs((now - hint.wall) - (uptime - hint.elapsed)) > 500) continue
            pending.remove(path)
            if (pending.isEmpty()) {
                entries.remove(folder)
                return
            }
        }
    }

    fun add(folder: String, sub: String) {
        val paths = entries.getOrPut(folder) { linkedMapOf() }
        val hint = Hint(wall(), elapsed())
        if ("" in paths || sub.isEmpty() || sub.length > 1024 || (sub !in paths && paths.size >= 16)) {
            paths.clear()
            paths[""] = hint
        } else paths[sub] = hint
    }

    fun drain(): Map<String, List<String?>> = entries.mapValues { (_, paths) ->
        paths.keys.map { it.ifEmpty { null } }
    }.also { entries.clear() }

    companion object {
        fun relevant(name: String): Boolean = name != ".stversions" && name != ".stfolder.tmp" &&
            !(name.endsWith(".tmp") && (name.startsWith(".syncthing.") || name.startsWith("~syncthing~")))
    }
}

/**
 * Observers are hints only. Android has no reliable success result for startWatching.
 * Every legal periodic check still runs the core's initial scan, including invisible root paths.
 * All descriptor/mapping operations run on one IO coroutine.
 */
internal class SmartFolders(
    private val scope: CoroutineScope,
    private val excluded: List<File>,
    private val factory: DirectoryWatchFactory = AndroidDirectoryWatchFactory,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main,
    private val changed: (Map<String, List<String?>>) -> Unit,
) {
    private companion object {
        const val LIMIT = 512
        const val ENUM_LIMIT = 8192
        const val MASK = FileObserver.CREATE or FileObserver.CLOSE_WRITE or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.MOVE_SELF or FileObserver.DELETE_SELF
        const val REMOVED = FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.MOVE_SELF or FileObserver.DELETE_SELF
        const val DIRECTORY = 0x40000000
    }
    private data class Watch(val id: String, val path: File, val sub: String, val parent: String? = null)
    private data class Branch(val parent: Watch, val name: String, val remove: Boolean)
    private var worker: Job? = null
    private var roots = emptyMap<String, String>()
    private val hints = ScanRanges()
    private val branches = LinkedHashSet<Branch>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    val revision = AtomicLong()
    // A callback can already have arrived while its 200 ms batch is still on IO.
    private var delivered = 0L
    val hasUndelivered get() = delivered != revision.get()

    fun releaseAfterHandoff(nativeDelaySeconds: Float, quietMs: Long): Boolean = synchronized(hints) {
        // An active transfer in A must not hide writes in B. Keep the overlap
        // when waiting a complete watcher tick plus a delayed flush can span
        // the entire idle period. Unknown delays cannot prove a safe handoff.
        if (hasUndelivered || !nativeDelaySeconds.isFinite() || nativeDelaySeconds < 0 ||
            nativeDelaySeconds * 2_000 >= quietMs) return false
        clear()
        true
    }

    @Volatile private var epoch = 0L

    fun clear() {
        epoch++
        worker?.cancel()
        roots = emptyMap()
        installed = null
        synchronized(hints) {
            hints.drain()
            branches.clear()
            delivered = revision.get()
        }
    }

    fun watch(paths: Map<String, String>): Job? {
        if (roots == paths) return installed
        clear()
        roots = paths
        val version = epoch
        val ready = Job()
        installed = ready
        val old = worker
        worker = scope.launch(io) {
            old?.join()
            val watches = mutableMapOf<Watch, DirectoryWatch>()
            val queue = ArrayDeque<Watch>()
            var count = 0
            fun install(w: Watch) {
                if (w in watches || watches.size >= LIMIT || version != epoch) return
                runCatching {
                    val observer = factory.create(w.path) callback@{ event, path ->
                        if (event and MASK == 0) return@callback
                        if (version != epoch || (w.parent != null && path != w.parent)) return@callback
                        val name = path.orEmpty()
                        if (!ScanRanges.relevant(name) || name == "." || name == ".." || '/' in name) return@callback
                        synchronized(hints) {
                            if (version != epoch) return@callback
                            revision.incrementAndGet()
                            val marker = name == ".stignore" || name == ".stfolder" || w.parent != null
                            val sub = if (name.isEmpty() || marker) w.sub else join(w.sub, name)
                            hints.add(w.id, sub)
                            if ((event and DIRECTORY != 0 || name.isEmpty() || w.parent != null) &&
                                branches.size < LIMIT) {
                                branches.add(Branch(w, name, event and REMOVED != 0))
                            }
                        }
                        signal.trySend(Unit)
                    }
                    observer.start()
                    watches[w] = observer
                }
            }

            fun enumerate() {
                count = 0
                while (queue.isNotEmpty() && version == epoch && watches.size < LIMIT) {
                    val w = queue.removeFirst()
                    if (w in watches || excluded.any { w.path.startsWith(it) }) continue
                    runCatching {
                        if (!Files.isDirectory(w.path.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                            !w.path.canRead() || w.path.canonicalFile != w.path) return@runCatching
                        install(w)
                        Files.newDirectoryStream(w.path.toPath()).use { stream ->
                            for (entry in stream) {
                                if (++count > ENUM_LIMIT || queue.size >= LIMIT || version != epoch) break
                                val name = entry.fileName.toString()
                                if (ScanRanges.relevant(name) && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                                    queue.addLast(Watch(w.id, entry.toFile(), join(w.sub, name)))
                                }
                            }
                        }
                    }
                }
                queue.clear()
            }
            try {
                paths.forEach { (id, path) ->
                    if (!File(path).isAbsolute) return@forEach
                    val root = runCatching { File(path).canonicalFile }.getOrNull() ?: return@forEach
                    if (!root.isAbsolute || root.parentFile == null) return@forEach
                    if (root.parentFile?.canRead() == true && paths.size < LIMIT / 2) install(Watch(id, root.parentFile!!, "", root.name))
                    queue.addLast(Watch(id, root, ""))
                }
                enumerate()
                Log.i("SmartSync", "watch count=${watches.size} periodic=true limited=${count >= ENUM_LIMIT || watches.size >= LIMIT}")
                ready.complete()
                for (tick in signal) {
                    delay(200)
                    val (dirty, changes, observed) = synchronized(hints) {
                        Triple(hints.drain(), branches.toList().also { branches.clear() }, revision.get())
                    }
                    if (dirty.isNotEmpty()) scope.launch(main) {
                        if (epoch == version) {
                            delivered = observed
                            changed(dirty)
                        }
                    }
                    for ((parent, name, remove) in changes) {
                        val file = if (name.isEmpty()) parent.path else File(parent.path, name)
                        val sub = if (parent.parent != null) "" else join(parent.sub, name)
                        if (remove) {
                            watches.keys.filter { it.id == parent.id && it.path.startsWith(file) }
                                .forEach { watches.remove(it)?.stop() }
                        } else queue.addLast(Watch(parent.id, file, sub))
                    }
                    enumerate()
                }
            } finally {
                ready.complete()
                watches.values.forEach { runCatching { it.stop() } }
            }
        }
        worker?.invokeOnCompletion { ready.complete() }
        return ready
    }
    private var installed: Job? = null
    private fun join(base: String, name: String) = if (base.isEmpty()) name else "$base/$name"
}
