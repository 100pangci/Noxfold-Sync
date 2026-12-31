package com.nutomic.syncthingandroid.service

import android.content.SharedPreferences
import android.os.Environment
import android.util.Log

import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.service.SyncthingService.State
import com.nutomic.syncthingandroid.util.logVerbose

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod

/**
 * Owns the configuration backup/restore logic: exporting config, keys, index
 * database and shared preferences into an (optionally encrypted) ZIP archive
 * below the path configured by [Constants.PREF_BACKUP_REL_PATH_TO_ZIP],
 * and importing them back.
 */
class ConfigBackupManager(private val service: SyncthingService,
                          private val preferences: SharedPreferences,
                          private val enableVerboseLog: Boolean) {

    @Volatile internal var safeToResume = true
        private set
    @Volatile internal var unsafeImport = false
        private set
    internal var checkpoint: (String, Int) -> Unit = { _, _ -> }
    private val journal get() = ConfigBackupTransactions.ImportJournal(service.filesDir)
    // A replacement Service can be created while the old caller is still
    // draining SAF. It must wait for that caller even before the journal exists.
    internal val pendingImport get() = importing || journal.pending

    internal fun recoverInterruptedImport(): Boolean = synchronized(importLock) {
        safeToResume = withConfigLock { journal.recover(::restorePreferences) }
        safeToResume
    }

    // The service enters maintenance on IO and awaits shutdown first. Wait for
    // any last editor/condition write before capturing or replacing the XML.
    private fun <T> withConfigLock(block: () -> T): T = runBlocking {
        ConditionalPauses.writes.withLock { block() }
    }

    /**
     * Exports the local config and keys to the backup zip file.
     */
    fun exportConfig(): Boolean {
        if (pendingImport || !safeToResume) return false
        Log.d(TAG, "exportConfig BEGIN")
        val targetZip = backupZipFile
        val password = preferences.getString(Constants.PREF_BACKUP_PASSWORD, "") ?: ""
        var success = false
        var phase = "prepare"
        try {
            if (service.currentState != State.DISABLED) {
                // Read a consistent view after the native process has exited.
                service.shutdownToStateBlocking(State.DISABLED)
            }

            success = ConfigBackupTransactions.writeValidatedAtomically(
                target = targetZip,
                write = { stagedZip ->
                    phase = "preferences"
                    val workDir = File(service.cacheDir, "config-export-${UUID.randomUUID()}")
                    if (!workDir.mkdirs()) throw IOException("Could not create export staging directory")
                    try {
                        val prefsFile = File(workDir, Constants.SHARED_PREFS_FILE)
                        FileOutputStream(prefsFile).use { fileOutputStream ->
                            ObjectOutputStream(fileOutputStream).use { objectOutputStream ->
                                objectOutputStream.writeObject(userPreferences(preferences.all))
                                objectOutputStream.flush()
                                fileOutputStream.fd.sync()
                            }
                        }

                        phase = "required-files"
                        val stagedConfig = withConfigLock {
                            val config = ConditionalPauses.forExport(service, workDir)
                            if (config.parentFile == workDir) config
                            else config.copyTo(File(workDir, Constants.CONFIG_FILE))
                        }
                        val includePaths = listOf(
                            stagedConfig,
                            Constants.getPrivateKeyFile(service),
                            Constants.getPublicKeyFile(service),
                            Constants.getHttpsCertFile(service),
                            Constants.getHttpsKeyFile(service),
                        )
                        includePaths.forEach { file ->
                            if (!file.isFile || file.length() == 0L) {
                                throw IOException("Required export file is missing or empty: ${file.name}")
                            }
                        }

                        phase = "archive"
                        val zip = if (password.isEmpty()) {
                            ZipFile(stagedZip)
                        } else {
                            ZipFile(stagedZip, password.toCharArray())
                        }
                        val parameters = ZipParameters().apply {
                            compressionMethod = CompressionMethod.DEFLATE
                            compressionLevel = CompressionLevel.NORMAL
                            if (password.isNotEmpty()) {
                                isEncryptFiles = true
                                encryptionMethod = EncryptionMethod.AES
                                aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                            } else {
                                isEncryptFiles = false
                            }
                        }
                        includePaths.forEach { zip.addFile(it, parameters) }
                        zip.addFile(prefsFile, parameters)
                        val database = Constants.getIndexDbFolder(service)
                        if (!Files.notExists(database.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            validateDatabase(database)
                            zip.addFolder(database, parameters)
                        }
                    } finally {
                        workDir.deleteRecursively()
                    }
                },
                validate = { stagedZip ->
                    phase = "extract"
                    val zip = if (password.isEmpty()) {
                        ZipFile(stagedZip)
                    } else {
                        ZipFile(stagedZip, password.toCharArray())
                    }
                    REQUIRED_BACKUP_FILES.forEach { name ->
                        if (zip.getFileHeader(name) == null) {
                            throw IOException("Generated backup is missing $name")
                        }
                    }
                    val validationDir = File(service.cacheDir, "config-export-check-${UUID.randomUUID()}")
                    try {
                        zip.extractAll(validationDir.absolutePath)
                        REQUIRED_BACKUP_FILES.forEach { name ->
                            val extracted = File(validationDir, name)
                            if (!extracted.isFile || extracted.length() == 0L) {
                                throw IOException("Generated backup failed validation for $name")
                            }
                        }
                        phase = "xml"
                        BackupConfig.read(File(validationDir, Constants.CONFIG_FILE), requireLoadable = true)
                        if (Constants.getIndexDbFolder(service).exists()) {
                            validateDatabase(File(validationDir, INDEX_DB_FOLDER))
                        }
                        phase = "install"
                    } finally {
                        validationDir.deleteRecursively()
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Export interrupted kind=${e.javaClass.simpleName}")
            success = false
        }
        // The atomic transaction intentionally translates failures to false. Never
        // log exception messages containing XML, archive entries, paths or credentials.
        if (!success) Log.w(TAG, "Export failed phase=$phase")
        Log.d(TAG, "exportConfig END")
        return success
    }

    /**
     * Imports config and keys from the backup zip file.
     *
     * @return True if the import was successful, false otherwise (eg if files aren't found).
     */
    fun importConfig(): Boolean = synchronized(importLock) {
        importing = true
        try {
            importLocked()
        } finally {
            importing = false
        }
    }

    private fun importLocked(): Boolean {
        unsafeImport = false
        if (journal.pending || !safeToResume) return false
        val zipFilePath = backupZipFile
        if (!zipFilePath.isFile) return false
        val importDir = File(service.filesDir, ".config-import-${UUID.randomUUID()}")
        val extracted = File(importDir, "extracted")
        var bridgesWereStarted: Boolean? = null
        var success = false
        val bridge = (service.application as SyncthingApp).safBridge
        try {
            if (!extracted.mkdirs()) throw IOException("Cannot create import staging directory")
            val password = preferences.getString(Constants.PREF_BACKUP_PASSWORD, "") ?: ""
            val zipFile = openZip(zipFilePath, password)
            validateZipEntryNames(zipFile)
            REQUIRED_BACKUP_FILES.forEach { name ->
                if (zipFile.getFileHeader(name) == null) throw IOException("Missing backup entry")
            }
            zipFile.extractAll(extracted.absolutePath)
            ensureExtractedTreeIsContained(extracted)
            val incoming = validateExtractedImport(extracted)
            val imported = readImportedPreferences(
                File(extracted, Constants.SHARED_PREFS_FILE),
                preferences.getString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, DEFAULT_BACKUP_REL_PATH)
                    ?: DEFAULT_BACKUP_REL_PATH,
                password,
            ).toMutableMap()
            // Commit the local attribution namespace with the new preferences.
            // A crash before imported() must not apply old automatic pauses.
            imported[ConditionalPauses.CONFIG_EPOCH] = UUID.randomUUID().toString()

            // Wait for the actual process exit before cutting off bridge observers.
            // Capture snapshots only after in-flight writes have reached a safe boundary.
            if (service.currentState != State.DISABLED || service.stopping) {
                service.shutdownToStateBlocking(State.DISABLED)
            }
            bridgesWereStarted = service.pauseSafBridgesForConfigImport()
            checkpoint("paused", -1)
            if (!bridge.awaitImportBoundary()) {
                unsafeImport = true
                return false
            }
            withConfigLock {
                if (!bridge.prepareImportedMappings(imported, incoming)) {
                    unsafeImport = true
                    return@withConfigLock
                }
                val oldPreferences = snapshotPreferences(preferences.all)
                // A missing mount, pending SAF grant or root-only folder can hide a valid
                // marker from the app UID. Never reset the entire index on that evidence.
                try {
                    success = journal.install(extracted, oldPreferences, { applyPreferences(imported) }, checkpoint)
                    if (success) ConditionalPauses.imported(service)
                } finally {
                    safeToResume = journal.recover(::restorePreferences, checkpoint)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Import failed kind=${e.javaClass.simpleName}")
        } finally {
            val wasStarted = bridgesWereStarted
            if (wasStarted != null) {
                if (safeToResume) {
                    try {
                        service.resumeSafBridgesAfterConfigImport(wasStarted)
                    } catch (_: Exception) {
                        safeToResume = false
                    }
                }
                if (!safeToResume) {
                    unsafeImport = true
                    Log.e(TAG, "Import recovery pending, leaving bridges and core stopped")
                }
            }
            importDir.deleteRecursively()
        }
        return success && safeToResume
    }

    /**
     * Get backup zip file.
     * Default: /storage/emulated/0/backups/syncthing/config.zip
     */
    private val backupZipFile: File
        get() = resolveBackupFile(
            Environment.getExternalStorageDirectory(),
            service.packageName,
            preferences.getString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, DEFAULT_BACKUP_REL_PATH),
        ) { service.getExternalFilesDir(null) }

    private fun openZip(path: File, password: String): ZipFile {
        val zip = if (password.isEmpty()) ZipFile(path) else ZipFile(path, password.toCharArray())
        if (password.isNotEmpty() && !zip.isEncrypted) {
            throw IOException("The ZIP is not encrypted, but a backup password is configured")
        }
        return zip
    }

    private fun validateZipEntryNames(zip: ZipFile) {
        val seen = HashSet<String>()
        for (header in zip.fileHeaders) {
            val name = header.fileName.replace('\\', '/')
            val normalized = name.removeSuffix("/")
            val segments = normalized.split('/')
            // A link may escape the staging tree before the post-extraction check.
            val fileType = header.externalFileAttributes?.getOrNull(3)?.toInt()?.and(0xf0)
            if (name.startsWith('/') || Regex("^[A-Za-z]:").containsMatchIn(name) ||
                fileType == 0xa0 || !seen.add(normalized) || segments.any { it in setOf("", ".", "..") }
            ) {
                throw IOException("Unsafe path in backup archive")
            }
        }
    }

    private fun ensureExtractedTreeIsContained(root: File) {
        val canonicalRoot = root.canonicalFile.toPath()
        root.walkTopDown().forEach { entry ->
            if (Files.isSymbolicLink(entry.toPath()) || !entry.canonicalFile.toPath().startsWith(canonicalRoot)) {
                throw IOException("Unsafe extracted backup entry")
            }
        }
    }

    private fun validateDatabase(database: File) {
        val main = File(database, "main.db")
        if (!database.isDirectory || Files.isSymbolicLink(database.toPath()) ||
            !main.isFile || Files.isSymbolicLink(main.toPath()) || main.length() == 0L || !main.canRead()) {
            throw IOException("Incomplete or inaccessible index database")
        }
    }

    private fun validateExtractedImport(extracted: File): List<BackupConfig.Folder> {
        REQUIRED_BACKUP_FILES.forEach { name ->
            val file = File(extracted, name)
            if (!file.isFile || file.length() == 0L) throw IOException("Missing backup entry")
        }
        val database = File(extracted, INDEX_DB_FOLDER)
        if (database.exists()) validateDatabase(database)
        return BackupConfig.read(File(extracted, Constants.CONFIG_FILE), requireLoadable = true)
    }

    private fun readImportedPreferences(
        file: File,
        backupPath: String,
        backupPassword: String,
    ): Map<String, Any> {
        val raw = ObjectInputStream(FileInputStream(file)).use { it.readObject() as? Map<*, *> }
            ?: throw IOException("Invalid shared preferences backup")
        val result = LinkedHashMap<String, Any>()
        for ((rawKey, value) in raw) {
            val key = rawKey as? String ?: throw IOException("Invalid preference key in backup")
            if (!isUserPreference(key)) {
                logV("importConfig: Ignoring obsolete/cache pref '$key'.")
                continue
            }
            when (value) {
                is Boolean, is String, is Int, is Float, is Long -> result[key] = value
                is Set<*> -> {
                    val strings = value.map {
                        it as? String ?: throw IOException("Invalid string-set preference '$key'")
                    }.toSet()
                    result[key] = strings
                }
                else -> Log.w(TAG, "importConfig: Ignoring unsupported preference type for '$key'")
            }
        }
        SmartPreferences.sanitizeImport(result)
        // Old schedule values must still be safe to read when smart sync is switched off.
        for ((key, range) in mapOf(
            Constants.PREF_SYNC_DURATION_MINUTES to 1..1440,
            Constants.PREF_SLEEP_INTERVAL_MINUTES to 1..30240,
        )) {
            val minutes = (result[key] as? String)?.toIntOrNull()
            if (minutes == null || minutes !in range) result.remove(key)
        }
        if (result[Constants.PREF_RUN_ON_TIME_SCHEDULE] !is Boolean) {
            result.remove(Constants.PREF_RUN_ON_TIME_SCHEDULE)
        }
        // Keep the destination's backup location and password, not the values from the source.
        result[Constants.PREF_BACKUP_REL_PATH_TO_ZIP] = backupPath
        result[Constants.PREF_BACKUP_PASSWORD] = backupPassword
        return result
    }

    private fun snapshotPreferences(values: Map<String, *>): Map<String, Any> =
        values.mapNotNull { (key, value) ->
            when (value) {
                is Boolean, is String, is Int, is Float, is Long -> key to value
                is Set<*> -> key to value.filterIsInstance<String>().toSet()
                else -> null
            }
        }.toMap()

    private fun applyPreferences(values: Map<String, Any>): Boolean = writePreferences(values)

    private fun restorePreferences(values: Map<String, Any>): Boolean {
        val restored = writePreferences(values)
        if (!restored) {
            Log.e(TAG, "importConfig: Failed to restore pre-import preferences")
        }
        return restored
    }

    private fun writePreferences(values: Map<String, Any>): Boolean {
        // Do not call clear() and put back a sampled value. The local operator
        // can issue STOP even while the import or its rollback is committing.
        val editor = preferences.edit()
        val forceKey = Constants.PREF_BTNSTATE_FORCE_START_STOP
        for (key in preferences.all.keys) {
            if (key != forceKey && key !in values) editor.remove(key)
        }
        for ((key, value) in values) {
            if (key == forceKey) continue
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Float -> editor.putFloat(key, value)
                is Long -> editor.putLong(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        return editor.commit()
    }

    private fun logV(logMessage: String) = logVerbose(TAG, enableVerboseLog, logMessage)

    companion object {
        private const val TAG = "ConfigBackupManager"
        private const val INDEX_DB_FOLDER = "index-v2"

        internal fun resolveBackupFile(
            storageRoot: File,
            packageName: String,
            configuredPath: String?,
            initializeExternalFiles: () -> File?,
        ): File {
            val relative = configuredPath?.takeIf { it.isNotEmpty() } ?: DEFAULT_BACKUP_REL_PATH
            val target = File(storageRoot, relative)
            // Only Android can provision the package directory on scoped storage.
            // Keep the configured destination even if the volume is unavailable.
            if (relative.startsWith("Android/data/$packageName/files/") && ".." !in relative.split('/')) {
                initializeExternalFiles()
            }
            return target
        }

        private val importLock = Any()
        @Volatile private var importing = false

        internal fun validateConfigXml(file: File) {
            BackupConfig.read(file)
        }

        private val REQUIRED_BACKUP_FILES = listOf(
            Constants.CONFIG_FILE,
            Constants.PRIVATE_KEY_FILE,
            Constants.PUBLIC_KEY_FILE,
            Constants.HTTPS_CERT_FILE,
            Constants.HTTPS_KEY_FILE,
            Constants.SHARED_PREFS_FILE,
        )

        private val DEPRECATED_PREFERENCES = setOf(
            "first_start", "advanced_folder_picker", "backup_folder_name", "bind_network",
            "log_to_file", "notification_type", "notify_crashes", "suggest_new_folder_root",
            "use_legacy_hashing", "pref_current_language", "restartOnWakeup",
            "wakelock_while_binary_running", "use_root", "important_news_shown_version",
        )

        private val CACHED_PREFERENCES = setOf(
            Constants.PREF_APP_START_COUNTER,
            Constants.PREF_BTNSTATE_FORCE_START_STOP,
            Constants.PREF_DEBUG_FACILITIES_AVAILABLE,
            Constants.PREF_EVENT_PROCESSOR_LAST_SYNC_ID,
            Constants.PREF_LAST_BINARY_VERSION,
            Constants.PREF_LOCAL_DEVICE_ID,
            Constants.PREF_LAST_RUN_TIME,
            Constants.PREF_LAST_CORE_RUN_AS_ROOT,
        )

        // Import rolls back from the unfiltered local snapshot. A source device's process
        // identity, force button and timestamps never describe the destination service.
        private fun isUserPreference(key: String): Boolean =
            key !in DEPRECATED_PREFERENCES && key !in CACHED_PREFERENCES &&
                key != ConditionalPauses.CONFIG_EPOCH &&
                !key.startsWith(SharedPreferencesSnapshotStore.STATE_PREFIX)

        internal fun userPreferences(values: Map<String, *>): Map<String, *> =
            values.filterKeys(::isUserPreference)

        /**
         * Default relative path of the backup zip below the external storage root.
         */
        private const val DEFAULT_BACKUP_REL_PATH = "backups/syncthing/config.zip"
    }
}
