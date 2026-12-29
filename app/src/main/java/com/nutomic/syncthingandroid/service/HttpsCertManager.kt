package com.nutomic.syncthingandroid.service

import android.util.Log
import com.nutomic.syncthingandroid.util.CertificateValidator

import com.nutomic.syncthingandroid.service.SyncthingService.HttpsCertReplaceResult
import com.nutomic.syncthingandroid.service.SyncthingService.OnHttpsCertReplaceResultListener
import com.nutomic.syncthingandroid.service.SyncthingService.OnServiceStateChangeListener
import com.nutomic.syncthingandroid.service.SyncthingService.State

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Owns the Web GUI HTTPS certificate replacement/reset logic:
 * stopping the binary, swapping or deleting the cert/key files, verifying that
 * Syncthing comes back online and rolling back to the previous certificate on failure.
 *
 * All lifecycle operations run on the main thread, marshalled via [replaceHttpsCertificate]
 * onto the service scope (Dispatchers.Main.immediate).
 */
class HttpsCertManager(private val service: SyncthingService, private val scope: CoroutineScope) {
    @Volatile private var operationInProgress = false
    private var deferredWatchdog: Job? = null
    private val pendingFile get() = File(service.filesDir, "https-cert-pending")
    private fun begin(listener: OnHttpsCertReplaceResultListener, block: (OnHttpsCertReplaceResultListener) -> Unit) {
        if (pendingFile.exists() || !service.acquireMaintenance { operationInProgress = true }) {
            listener.onResult(HttpsCertReplaceResult.FAILED, "Another maintenance operation is still in progress.")
            return
        }
        block(OnHttpsCertReplaceResultListener { result, detail ->
            operationInProgress = false
            service.evaluateRunConditions()
            listener.onResult(result, detail)
        })
    }

    /**
     * Replaces the Web GUI HTTPS certificate and key with the supplied PEM bytes, then restarts
     * Syncthing so the new files take effect. If the restart fails to bring the Web GUI back online,
     * the previous certificate and key are restored automatically.
     *
     * The bytes are expected to already be validated (see [com.nutomic.syncthingandroid.util.CertificateValidator]).
     * The whole start/stop lifecycle is marshalled onto the main thread because the binary
     * orchestration fields are only safe to touch there.
     */
    fun replaceHttpsCertificate(certPem: ByteArray, keyPem: ByteArray,
                                listener: OnHttpsCertReplaceResultListener) {
        scope.launch {
            begin(listener) { completion ->
                val fingerprint = CertificateValidator.leafFingerprint(certPem)
                if (fingerprint == null) completion.onResult(HttpsCertReplaceResult.FAILED, "Invalid certificate.")
                else doReplaceHttpsCertificate(certPem, keyPem, completion)
            }
        }
    }

    /**
     * Deletes the user-supplied HTTPS certificate/key so Syncthing regenerates a fresh self-signed
     * certificate at the next start, then restarts (with rollback on failure).
     */
    fun resetHttpsCertificate(listener: OnHttpsCertReplaceResultListener) {
        scope.launch { begin(listener, ::doResetHttpsCertificate) }
    }

    private fun doReplaceHttpsCertificate(certPem: ByteArray, keyPem: ByteArray,
                                          listener: OnHttpsCertReplaceResultListener) {
        // shutdown() defers while STARTING; wait it out so our file writes don't race the binary.
        if (service.currentState == State.STARTING) {
            scope.launch {
                delay(DEFERRED_RETRY_DELAY_MS)
                doReplaceHttpsCertificate(certPem, keyPem, listener)
            }
            return
        }

        val certFile = Constants.getHttpsCertFile(service)
        val keyFile = Constants.getHttpsKeyFile(service)

        // Stop the binary so it releases the cert/key before we overwrite them. The binary's
        // kill/join runs on the service's shutdown executor; continue once it has exited.
        val continueReplace = {
            backupWriteAndVerify(certFile, keyFile, certPem, keyPem, listener)
        }
        if (service.currentState != State.DISABLED) {
            service.shutdownToState(State.DISABLED) { continueReplace() }
        } else {
            continueReplace()
        }
    }

    private fun backupWriteAndVerify(certFile: File, keyFile: File, certPem: ByteArray, keyPem: ByteArray,
                                     listener: OnHttpsCertReplaceResultListener) {
        val backups = try {
            backupPair(certFile, keyFile)
        } catch (e: IOException) {
            if (service.shouldRunAfterRestart()) service.launchStartupTask(SyncthingRunnable.Command.main)
            listener.onResult(HttpsCertReplaceResult.FAILED, e.message)
            return
        }
        val (certBak, keyBak) = backups

        try {
            writeBytesAtomic(certFile, certPem)
            writeBytesAtomic(keyFile, keyPem)
            restrictToOwner(keyFile)
        } catch (e: IOException) {
            Log.e(TAG, "doReplaceHttpsCertificate: Failed to write new cert/key", e)
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
            if (service.shouldRunAfterRestart()) {
                service.launchStartupTask(SyncthingRunnable.Command.main)
            }
            listener.onResult(HttpsCertReplaceResult.FAILED, e.message)
            return
        }

        applyCertChangeWithVerify(certFile, keyFile, certBak, keyBak, CertificateValidator.leafFingerprint(certPem), listener)
    }

    private fun doResetHttpsCertificate(listener: OnHttpsCertReplaceResultListener) {
        if (service.currentState == State.STARTING) {
            scope.launch {
                delay(DEFERRED_RETRY_DELAY_MS)
                doResetHttpsCertificate(listener)
            }
            return
        }

        val certFile = Constants.getHttpsCertFile(service)
        val keyFile = Constants.getHttpsKeyFile(service)

        val continueReset = {
            try {
                val (certBak, keyBak) = backupPair(certFile, keyFile)
                // Moving the files out makes Syncthing generate a new self-signed certificate.
                applyCertChangeWithVerify(certFile, keyFile, certBak, keyBak, null, listener)
            } catch (e: IOException) {
                if (service.shouldRunAfterRestart()) service.launchStartupTask(SyncthingRunnable.Command.main)
                listener.onResult(HttpsCertReplaceResult.FAILED, e.message)
            }
        }
        if (service.currentState != State.DISABLED) {
            service.shutdownToState(State.DISABLED) { continueReset() }
        } else {
            continueReset()
        }
    }

    private fun applyCertChangeWithVerify(certFile: File, keyFile: File,
                                          certBak: File?, keyBak: File?,
                                          expectedFingerprint: String?,
                                          listener: OnHttpsCertReplaceResultListener) {
        try {
            writeBytesAtomic(pendingFile, (expectedFingerprint ?: RESET_MARKER).toByteArray())
        } catch (e: IOException) {
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
            if (service.shouldRunAfterRestart()) service.launchStartupTask(SyncthingRunnable.Command.main)
            listener.onResult(HttpsCertReplaceResult.FAILED, e.message)
            return
        }
        if (service.shouldRunAfterRestart()) {
            verifyRestartAndRollback(certFile, keyFile, certBak, keyBak, expectedFingerprint, listener)
        } else {
            // Retain backups across service/process death until the next actual startup.
            listener.onResult(HttpsCertReplaceResult.SUCCESS_PENDING_START, null)
        }
    }

    /**
     * Restarts the binary and watches the service state: success on reaching ACTIVE, failure on
     * ERROR / an abnormal STARTING&rarr;DISABLED transition (crashed binary) / a watchdog timeout.
     * On failure the backed-up cert/key are restored and a known-good instance is brought back up.
     */
    private fun verifyRestartAndRollback(certFile: File, keyFile: File,
                                         certBak: File?, keyBak: File?,
                                         expectedFingerprint: String?,
                                         listener: OnHttpsCertReplaceResultListener) {
        var resolved = false
        var sawStarting = false
        var verifyListener: OnServiceStateChangeListener? = null
        var watchdogJob: Job? = null

        val finishSuccess = {
            deleteQuietly(pendingFile)
            if (!pendingFile.exists()) {
                deleteQuietly(certBak)
                deleteQuietly(keyBak)
            }
            listener.onResult(HttpsCertReplaceResult.SUCCESS, null)
            Unit
        }
        val finishFailure = { detail: String ->
            // Stop/join before restoring: Go may still be regenerating TLS files.
            val restartWithPreviousCertificate = {
                val certRestored = restoreFile(certBak, certFile)
                val keyRestored = restoreFile(keyBak, keyFile)
                deleteQuietly(pendingFile)
                if (certRestored && keyRestored && service.shouldRunAfterRestart()) {
                    service.launchStartupTask(SyncthingRunnable.Command.main)
                }
                val message = if (certRestored && keyRestored) detail else "$detail Backup restoration failed; recover the retained backup files."
                listener.onResult(HttpsCertReplaceResult.FAILED, message)
            }
            service.shutdownToState(State.INIT, allowStarting = true) { restartWithPreviousCertificate() }
            Unit
        }

        val verifyActive = {
            if (certificateMatches(certFile, expectedFingerprint)) finishSuccess()
            else finishFailure("Syncthing rejected the supplied certificate.")
        }

        verifyListener = OnServiceStateChangeListener { state ->
            if (resolved) {
                return@OnServiceStateChangeListener
            }
            if (state == State.STARTING) {
                sawStarting = true
                return@OnServiceStateChangeListener
            }
            val success = state == State.ACTIVE
            val failure = state == State.ERROR || (sawStarting && state == State.DISABLED)
            if (!success && !failure) {
                return@OnServiceStateChangeListener
            }
            resolved = true
            watchdogJob?.cancel()
            // Defer unregister + lifecycle work out of onServiceStateChange's listener iteration.
            scope.launch {
                yield()
                service.unregisterOnServiceStateChangeListener(verifyListener!!)
                if (success) {
                    verifyActive()
                } else {
                    finishFailure("Syncthing did not come online with the new certificate.")
                }
            }
        }

        // registerOnServiceStateChangeListener replays the current state (DISABLED) synchronously;
        // that is ignored because sawStarting is still false.
        service.registerOnServiceStateChangeListener(verifyListener)
        watchdogJob = scope.launch {
            delay(HTTPS_CERT_VERIFY_TIMEOUT_MS)
            if (resolved) {
                return@launch
            }
            resolved = true
            service.unregisterOnServiceStateChangeListener(verifyListener!!)
            if (service.currentState == State.ACTIVE) {
                verifyActive()
            } else {
                finishFailure("Syncthing did not come online with the new certificate.")
            }
        }
        service.launchStartupTask(SyncthingRunnable.Command.main)
    }

    private fun certificateMatches(file: File, expected: String?): Boolean {
        val actual = runCatching { CertificateValidator.leafFingerprint(file.readBytes()) }.getOrNull()
        return actual != null && (expected == null || actual == expected)
    }

    private fun backupPath(file: File) = File(file.parentFile, file.name + ".noxfold-cert-backup")

    private fun backupFile(file: File): File? {
        if (!file.exists()) return null
        val bak = backupPath(file)
        if (bak.exists() || !file.renameTo(bak)) throw IOException("Failed to back up " + file.name)
        return bak
    }

    private fun backupPair(certFile: File, keyFile: File): Pair<File?, File?> {
        val certBak = backupFile(certFile)
        return try {
            certBak to backupFile(keyFile)
        } catch (e: IOException) {
            restoreFile(certBak, certFile)
            throw e
        }
    }

    private fun restoreFile(bak: File?, target: File): Boolean {
        if (bak == null) return !target.exists() || target.delete()
        if (!bak.exists() || !bak.renameTo(target)) {
            Log.e(TAG, "Failed to restore " + target.name + "; retained backup at " + bak.path)
            return false
        }
        return true
    }

    /** Called after a deferred certificate's next actual core startup. */
    fun verifyDeferredCertificate(state: State) {
        if (operationInProgress || !pendingFile.isFile) return
        if (state == State.STARTING) {
            deferredWatchdog?.cancel()
            deferredWatchdog = scope.launch {
                delay(HTTPS_CERT_VERIFY_TIMEOUT_MS)
                if (service.currentState == State.STARTING) verifyDeferredCertificate(State.ERROR)
            }
            return
        }
        if (state == State.DISABLED || state == State.INIT) {
            deferredWatchdog?.cancel()
            deferredWatchdog = null
            return
        }
        if (state != State.ACTIVE && state != State.ERROR) return
        // This may be the watchdog itself; avoid cancelling its rollback continuation.
        deferredWatchdog = null
        val expectedMarker = runCatching { pendingFile.readText() }.getOrNull() ?: return
        val certFile = Constants.getHttpsCertFile(service)
        val keyFile = Constants.getHttpsKeyFile(service)
        val certBak = backupPath(certFile).takeIf { it.exists() }
        val keyBak = backupPath(keyFile).takeIf { it.exists() }
        if (state == State.ACTIVE && certificateMatches(certFile, expectedMarker.takeUnless { it == RESET_MARKER })) {
            deleteQuietly(pendingFile)
            if (!pendingFile.exists()) {
                deleteQuietly(certBak)
                deleteQuietly(keyBak)
            }
            return
        }
        operationInProgress = true
        val rollback: () -> Unit = {
            val certRestored = restoreFile(certBak, certFile)
            val keyRestored = restoreFile(keyBak, keyFile)
            deleteQuietly(pendingFile)
            operationInProgress = false
            service.evaluateRunConditions()
            Log.w(TAG, "Deferred HTTPS certificate verification failed; rollback success=${certRestored && keyRestored}")
            if (certRestored && keyRestored && service.shouldRunAfterRestart()) {
                service.launchStartupTask(SyncthingRunnable.Command.main)
            }
        }
        // Even ERROR can leave the runner alive until shutdown completes.
        service.shutdownToState(State.INIT, allowStarting = true, onShutdownComplete = rollback)
    }

    /** A config import replaces the certificate pair; it must not be undone by an older pending change. */
    internal val busy get() = operationInProgress
    fun hasPendingChange(): Boolean = operationInProgress || pendingFile.exists()

    private fun deleteQuietly(file: File?) {
        if (file != null && file.exists() && !file.delete()) {
            Log.w(TAG, "deleteQuietly: Failed to delete " + file.name)
        }
    }

    private fun writeBytesAtomic(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(data)
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            deleteQuietly(tmp)
            throw IOException("Failed to rename " + tmp.name + " to " + target.name)
        }
    }

    private fun restrictToOwner(file: File) {
        // Mirror syncthing core, which writes the HTTPS key with 0600 permissions.
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
    }

    companion object {
        private const val TAG = "HttpsCertManager"
        private const val RESET_MARKER = "reset"

        /**
         * Backstop timeout for [verifyRestartAndRollback] in case the state machine never reaches
         * a terminal state (e.g. the binary crashed via a path that doesn't transition to ERROR).
         */
        private const val HTTPS_CERT_VERIFY_TIMEOUT_MS = 30000L

        private const val DEFERRED_RETRY_DELAY_MS = 1000L
    }
}
