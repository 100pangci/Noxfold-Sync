package com.nutomic.syncthingandroid.service

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Small rollback-capable filesystem transactions used by config import/export. */
internal object ConfigBackupTransactions {

    data class Replacement(val staged: File?, val target: File)

    /**
     * Writes and validates a sibling temporary file before atomically installing it. The
     * previous target remains available if writing, validation, or replacement fails.
     */
    fun writeValidatedAtomically(
        target: File,
        write: (File) -> Unit,
        validate: (File) -> Unit,
        replace: (File, File) -> Boolean = ::replaceSingle,
    ): Boolean {
        val parent = target.parentFile ?: return false
        if (target.isDirectory) return false
        if ((!parent.isDirectory && !parent.mkdirs()) || !parent.isDirectory) return false
        val staged = try {
            File.createTempFile(".${target.name}-", ".part", parent)
        } catch (_: IOException) {
            return false
        }
        return try {
            staged.delete()
            write(staged)
            if (!staged.isFile || staged.length() == 0L) return false
            validate(staged)
            replace(staged, target)
        } catch (_: Exception) {
            false
        } finally {
            staged.deleteRecursively()
        }
    }

    /**
     * Replaces a set of live files/directories as one rollback-capable operation. A null or
     * missing staged path means that the target should be removed after successful commit.
     * [checkpoint] is an internal failure-injection seam for regression tests.
     */
    fun replaceAll(
        replacements: List<Replacement>,
        backupDir: File,
        commit: () -> Boolean = { true },
        checkpoint: (stage: String, index: Int) -> Unit = { _, _ -> },
        onRollbackFailure: () -> Unit = {},
        journaled: Boolean = false,
    ): Boolean {
        if ((!backupDir.isDirectory && !backupDir.mkdirs()) || !backupDir.isDirectory) return false
        data class Applied(val target: File, val backup: File?, var installed: Boolean = false)
        val applied = ArrayList<Applied>()
        try {
            replacements.forEachIndexed { index, replacement ->
                checkpoint("before", index)
                val target = replacement.target
                val backup = if (target.exists()) {
                    File(backupDir, index.toString()).also {
                        if (it.exists()) throw IOException("Unfinished config transaction")
                        if (!target.renameTo(it)) throw IOException("Could not stage old ${target.name}")
                    }
                } else {
                    null
                }
                val entry = Applied(target, backup)
                applied.add(entry)
                val staged = replacement.staged
                if (staged != null) {
                    if (!staged.exists()) throw IOException("Staged import entry is missing: ${staged.name}")
                    if (!staged.renameTo(target)) throw IOException("Could not install ${target.name}")
                    entry.installed = true
                }
                checkpoint("installed", index)
            }
            if (!commit()) throw IOException("Config import commit was rejected")
            if (journaled) return true
            // Backups are no longer needed after the data and preferences committed. Cleanup is
            // best-effort: a leftover stays outside live config paths and is safer than rollback.
            applied.forEach { it.backup?.deleteRecursively() }
            backupDir.delete()
            return true
        } catch (_: Exception) {
            // The durable journal uses the same recovery path here and on cold start.
            if (journaled) return false
            var rollbackSucceeded = true
            for (entry in applied.asReversed()) {
                if (entry.installed && entry.target.exists()) {
                    if (!entry.target.deleteRecursively()) rollbackSucceeded = false
                }
                val backup = entry.backup
                if (backup != null) {
                    if (!backup.exists() || !backup.renameTo(entry.target)) {
                        // Keep the backup for manual recovery rather than deleting the only copy.
                        rollbackSucceeded = false
                    }
                }
            }
            if (!rollbackSucceeded) onRollbackFailure()
            return false
        }
    }

    /**
     * A single private, crash-recoverable import. The journal is atomically published
     * before the first rename. Per-slot backup names are deterministic. The old
     * preferences include the destination's last verified snapshots. saf_recovery
     * stays untouched throughout. All live paths come from the application, never
     * from the archive or the journal.
     */
    internal class ImportJournal(private val filesDir: File) {
        private val journal = File(filesDir, ".config-import-pending")
        private val previous = File(journal, "previous")
        private val targets = listOf(
            Constants.CONFIG_FILE, Constants.PRIVATE_KEY_FILE, Constants.PUBLIC_KEY_FILE,
            Constants.HTTPS_CERT_FILE, Constants.HTTPS_KEY_FILE, "index-v2",
        ).map { File(filesDir, it) }

        val pending: Boolean get() = journal.exists()

        fun install(
            staged: File,
            oldPreferences: Map<String, Any>,
            commit: () -> Boolean,
            checkpoint: (String, Int) -> Unit,
        ): Boolean {
            check(!pending)
            val publishing = File(staged.parentFile, "journal")
            if (!publishing.mkdir()) throw IOException("Cannot create rollback journal")
            FileOutputStream(File(publishing, "original")).use { stream ->
                ObjectOutputStream(stream).use { out ->
                    out.writeInt(targets.size)
                    targets.forEach { out.writeBoolean(it.exists()) }
                    out.writeObject(oldPreferences)
                    out.flush()
                    stream.fd.sync()
                }
            }
            if (!publishing.renameTo(journal)) throw IOException("Cannot publish rollback journal")
            checkpoint("published", -1)
            return replaceAll(
                replacements = targets.map { target ->
                    Replacement(File(staged, target.name).takeIf { it.exists() }, target)
                },
                backupDir = previous,
                checkpoint = checkpoint,
                journaled = true,
                commit = {
                    val saved = commit()
                    checkpoint("preferences", -1)
                    saved && retire()
                },
            )
        }

        /**
         * Idempotent even when a process dies between two renames during recovery.
         * Missing backup + originally present means the original has not moved or
         * has already been restored. Never discard a remaining original on failure.
         */
        fun recover(
            restore: (Map<String, Any>) -> Boolean,
            checkpoint: (String, Int) -> Unit = { _, _ -> },
        ): Boolean {
            if (!pending) return true
            return try {
                val existed = BooleanArray(targets.size)
                val original = ObjectInputStream(FileInputStream(File(journal, "original"))).use { input ->
                    check(input.readInt() == targets.size)
                    existed.indices.forEach { existed[it] = input.readBoolean() }
                    @Suppress("UNCHECKED_CAST")
                    (input.readObject() as Map<String, Any>)
                }
                for (index in targets.indices.reversed()) {
                    checkpoint("rollback", index)
                    val backup = File(previous, index.toString())
                    val target = targets[index]
                    if (backup.exists() || !existed[index]) {
                        if (target.exists() && !target.renameTo(File(journal, "discard-$index"))) return false
                        if (existed[index] && !backup.renameTo(target)) return false
                    }
                    if (target.exists() != existed[index]) return false
                }
                restore(original) && retire()
            } catch (_: Exception) {
                false
            }
        }

        // The rename is the commit point. A crash during best-effort deletion of
        // retired files may leave a private copy but cannot undo a committed import.
        private fun retire(): Boolean {
            val retired = File(filesDir, ".config-import-retired-${UUID.randomUUID()}")
            if (!journal.renameTo(retired)) return false
            runCatching { retired.deleteRecursively() }
            return true
        }
    }

    private fun replaceSingle(staged: File, target: File): Boolean {
        if (target.isDirectory) return false
        if (!target.exists()) return staged.renameTo(target)
        try {
            Files.move(
                staged.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            return true
        } catch (_: Exception) {
            // Rollback-capable same-filesystem fallback.
        }
        try {
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return true
        } catch (_: Exception) {
            // Only use a backup rename if ordinary replacement is unsupported too.
        }
        val backup = File(target.parentFile, ".${target.name}-backup-${UUID.randomUUID()}")
        if (!target.renameTo(backup)) return false
        if (!staged.renameTo(target)) {
            backup.renameTo(target)
            return false
        }
        backup.deleteRecursively()
        return true
    }
}
