package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.util.json as jsonCodec
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import net.lingala.zip4j.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

/** Uses the production scheduler, merge, commit gate and private files with an isolated SAF tree. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SyncthingApp::class)
@OptIn(ExperimentalCoroutinesApi::class)
class SmartSafBridgeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uri = Uri.parse("content://fake.documents/tree/fixture")
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val provider = TestTree()

    @Before
    fun grant() {
        context.contentResolver.takePersistableUriPermission(uri, flags)
    }

    @Test
    fun sleepingSkipsPeriodicWorkAndOnlyCommittedChangesRequestCore() = runTest {
        val bridge = SafBridge(context, StandardTestDispatcher(testScheduler)) { provider }
        val local = File(bridge.register(uri))
        val rescans = mutableListOf<String>()
        bridge.onForwardedDirChanged = { rescans += it }
        bridge.setSmartSleeping(true)
        bridge.startAll()
        try {
            runCurrent()
            val initial = provider.scans
            assertEquals(1, initial)
            advanceTimeBy(86_400_000)
            assertEquals(initial, provider.scans)
            provider.files["sent.txt"] = "local"
            repeat(1_000) { context.contentResolver.notifyChange(uri, null) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(bridge.smartBusy)
            advanceTimeBy(5_001)
            assertEquals("local", File(local, "sent.txt").readText())
            assertEquals(initial + 1, provider.scans)
            repeat(10) { context.contentResolver.notifyChange(uri, null) }
            shadowOf(Looper.getMainLooper()).idle()
            advanceTimeBy(5_001)
            assertEquals(listOf(local.absolutePath), rescans)
            // A provider that misses notifications is still checked before core startup.
            provider.files["lost.txt"] = "without notification"
            val ready = bridge.prepareSmartStart()
            assertTrue(ShadowLog.getLogsForTag("SafBridge").takeLast(8).joinToString { it.msg }, ready)
            assertTrue(bridge.smartReady(local.absolutePath))
            assertEquals("without notification", File(local, "lost.txt").readText())
            assertEquals(2, rescans.size)
            File(local, "received.txt").writeText("from core")
            assertFalse("new work invalidates the idle candidate", bridge.verifySmartIdle())
            assertEquals("from core", provider.files["received.txt"])
            assertTrue(bridge.verifySmartIdle())
            assertEquals(2, rescans.size)
            bridge.setSmartSleeping(true)
            val after = provider.scans
            advanceTimeBy(30 * 60_000L)
            assertEquals(after, provider.scans)
        } finally {
            bridge.stopAll()
            bridge.unregister(local.absolutePath)
        }
    }

    @Test
    fun sameSizeProviderEditImmediatelyAfterWritebackSurvivesTwoChecks() = runTest {
        val bridge = SafBridge(context, StandardTestDispatcher(testScheduler)) { provider }
        val local = File(bridge.register(uri))
        val item = File(local, "item")
        bridge.setSmartSleeping(true)
        bridge.startAll()
        try {
            assertTrue(bridge.prepareSmartStart())
            assertTrue(File(local, ".stfolder").mkdirs())
            item.writeText("remote")
            assertFalse(bridge.verifySmartIdle())
            assertEquals("remote", provider.files[item.name])

            // The provider has no reliable mtime and the user edits before a second pass.
            provider.files[item.name] = "edited"
            repeat(2) { bridge.verifySmartIdle() }
            assertEquals("edited", provider.files[item.name])
            assertEquals("edited", item.readText())
            assertEquals(1, provider.writes)
            assertTrue(bridge.writebackConfirmed(local.absolutePath))
        } finally {
            bridge.stopAll()
            bridge.unregister(local.absolutePath)
        }
    }

    @Test
    fun mixedSessionNeedsIntactMarkerAndExactVerifiedMirrorAfterProviderFailure() = runTest {
        val bridge = SafBridge(context, StandardTestDispatcher(testScheduler)) { provider }
        val path = bridge.register(uri)
        val local = File(path)
        provider.files["existing"] = "verified"
        bridge.setSmartSleeping(true)
        bridge.startAll()
        try {
            assertTrue(bridge.prepareSmartStart())
            provider.throwOnScan = true
            assertFalse(bridge.prepareSmartStart())
            assertFalse(bridge.safeWhileUnavailable(path))
            val marker = File(local, ".stfolder")
            assertTrue(marker.mkdirs())
            assertTrue(bridge.safeWhileUnavailable(path))
            assertFalse(bridge.safeWhileUnavailable(path, "../.stfolder"))
            assertFalse(bridge.safeWhileUnavailable(path, ".stfolder/custom"))
            File(marker, "custom").writeText("marker")
            assertTrue(bridge.safeWhileUnavailable(path, ".stfolder/custom"))
            assertTrue(bridge.smartFailed)
            val existing = File(local, "existing")
            existing.writeText("modified")
            assertFalse(bridge.safeWhileUnavailable(path))
            assertTrue(existing.delete())
            assertFalse(bridge.safeWhileUnavailable(path))
            assertEquals("verified", provider.files["existing"])
        } finally {
            bridge.stopAll()
            bridge.unregister(path)
        }
    }

    @Test
    fun unsuccessfulWriteAndDeletionSurviveRecreationAndGrantLoss() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bridge = SafBridge(context, dispatcher) { provider }
        val local = File(bridge.register(uri))
        provider.files["to-delete.txt"] = "unchanged"
        bridge.setSmartSleeping(true)
        bridge.startAll()
        val recreated = SafBridge(context, dispatcher) { provider }
        try {
            assertTrue(bridge.prepareSmartStart())
            File(local, ".stfolder").mkdirs()
            assertTrue(File(local, "to-delete.txt").delete())
            val target = File(local, "received.txt")
            target.writeText("remote")
            provider.rejectWrites = true
            assertFalse(bridge.verifySmartIdle())
            assertTrue(bridge.smartFailed)
            assertFalse(bridge.smartReady(local.absolutePath))
            assertEquals("remote", target.readText())
            assertFalse(provider.files.containsKey("received.txt"))
            // Config import passed preflight but was cancelled immediately after pausing.
            assertTrue(bridge.pauseForConfigImport())
            bridge.stopAll()
            context.contentResolver.releasePersistableUriPermission(uri, flags)
            recreated.setSmartSleeping(true)
            recreated.startAll()
            assertFalse(recreated.prepareSmartStart())
            assertTrue(recreated.smartFailed)
            provider.rejectWrites = false
            val other = Uri.parse("content://fake.documents/tree/other")
            context.contentResolver.takePersistableUriPermission(other, flags)
            assertFalse(recreated.reauthorize(local.absolutePath, other))
            assertTrue(recreated.needsAuthorization(local.absolutePath))
            grant()
            assertTrue(recreated.reauthorize(local.absolutePath, uri))
            assertTrue(recreated.prepareSmartStart())
            assertFalse(recreated.smartFailed)
            assertEquals("remote", provider.files["received.txt"])
            assertFalse(provider.files.containsKey("to-delete.txt"))
            assertTrue(recreated.verifySmartIdle())
            assertEquals(setOf("received.txt"), provider.files.keys)
            assertEquals("remote", target.readText())
            assertFalse(File(local, "to-delete.txt").exists())
        } finally {
            bridge.stopAll()
            recreated.stopAll()
            recreated.unregister(local.absolutePath)
        }
    }

    @Test
    fun rejectedImportCommitPreservesUnfinishedDeletionAndWrite() = exerciseImport("rejected")

    @Test fun cancelledAfterPause() = exerciseImport("paused")
    @Test fun interruptedAfterReplacingKeys() = exerciseImport("installed")
    @Test fun failedRollbackCanResumeAfterProcessRecreation() = exerciseImport("rollback")
    @Test fun committedImportRetainsTheLocalRecoveryBaseline() = exerciseImport("success")
    @Test fun replacementTreeIsRejectedBeforeRenamingAnyFile() = exerciseImport("remapped")
    @Test fun emptyConfigurationIsRejectedBeforePausingTheBridge() = exerciseImport("unloadable")

    private fun exerciseImport(fault: String) = runTest {
        val app = context as SyncthingApp
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bridge = SafBridge(context, dispatcher) { provider }
        ReflectionHelpers.setField(app, "safBridge\$delegate", lazy { bridge })
        val service = Robolectric.buildService(SyncthingService::class.java).get()
        ReflectionHelpers.setField(service, "currentState", SyncthingService.State.DISABLED)
        val local = File(bridge.register(uri))
        val a = File(local, "A")
        val b = File(local, "B")
        provider.files["A"] = "baseline"
        bridge.setSmartSleeping(true)
        bridge.startAll()
        val rebuilt = SafBridge(context, dispatcher) { provider }
        try {
            assertTrue(bridge.prepareSmartStart())
            File(local, ".stfolder").mkdirs()
            Constants.getConfigFile(app).writeText("""<configuration version="37">
                <folder id="fixture" path="$local"/>
                <gui><address>127.0.0.1:8384</address><apikey>fixture</apikey></gui>
                <options/>
            </configuration>""")
            val live = listOf(Constants.getPrivateKeyFile(app), Constants.getPublicKeyFile(app),
                Constants.getHttpsCertFile(app), Constants.getHttpsKeyFile(app),
                Constants.getIndexDbFolder(app).apply { mkdirs() }.resolve("main.db"))
            live.forEach { it.writeText("archived") }
            val prefs = app.preferences
            prefs.edit().putString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, "isolated/fixture.zip").commit()
            val originalMappings = prefs.getString(SafBridge.PREF_MAPPINGS, null)
            if (fault == "remapped") {
                prefs.edit().putString(SafBridge.PREF_MAPPINGS,
                    jsonCodec.encodeToString(mapOf(local.absolutePath to "content://fake.documents/tree/other"))).commit()
            }
            assertTrue(ConfigBackupManager(service, prefs, false).exportConfig())
            if (fault == "unloadable") {
                val staged = File(app.cacheDir, Constants.CONFIG_FILE).apply { writeText("<configuration/>") }
                ZipFile(File(Environment.getExternalStorageDirectory(), "isolated/fixture.zip")).addFile(staged)
            }
            prefs.edit().putString(SafBridge.PREF_MAPPINGS, originalMappings).commit()
            assertFalse(ConfigBackupManager.userPreferences(prefs.all).keys.any {
                it.startsWith(SharedPreferencesSnapshotStore.STATE_PREFIX)
            })
            live.forEach { it.writeText("original") }
            prefs.edit().putString("theme", "original")
                .putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_FORCE_STOP)
                .putString(ConditionalPauses.CONFIG_EPOCH, "original attribution").commit()
            val oldConfig = Constants.getConfigFile(app).readText().replace("<options/>", "<options></options>")
            Constants.getConfigFile(app).writeText(oldConfig)
            assertTrue(a.delete())
            b.writeText("from remote")
            provider.rejectWrites = true
            assertFalse(bridge.verifySmartIdle())
            val changes = mutableListOf<String>()
            rebuilt.onForwardedDirChanged = { changes += it }
            var rejected = false
            val rejecting = object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val delegate = prefs.edit()
                    return object : SharedPreferences.Editor by delegate {
                        override fun clear(): SharedPreferences.Editor = apply { delegate.clear() }
                        override fun commit(): Boolean {
                            val committed = delegate.commit()
                            if (rejected) return committed
                            rejected = true
                            return false
                        }
                    }
                }
            }
            val recovery = app.getSharedPreferences("saf_recovery", Context.MODE_PRIVATE)
            val pending = recovery.all
            assertTrue(pending.containsKey(SafBridge.hashOf(uri)))
            val manager = ConfigBackupManager(service, if (fault == "rejected") rejecting else prefs, false)
            val phases = mutableListOf<String>()
            manager.checkpoint = { phase, index ->
                phases += phase
                if (phase == "paused") assertTrue(ConfigBackupManager(service, prefs, false).pendingImport)
                when {
                    fault == "paused" && phase == "paused" -> throw CancellationException("test")
                    fault == "installed" && phase == "installed" && index == 1 -> throw IOException("test")
                    fault == "rollback" && (phase == "preferences" || phase == "rollback" && index == 2) ->
                        throw IOException("test")
                }
            }
            assertEquals(fault == "success", manager.importConfig())
            if (fault == "unloadable") assertTrue(phases.isEmpty())
            else assertTrue("fault must occur after preflight", "paused" in phases)
            when (fault) {
                "rejected" -> assertTrue(rejected)
                "installed" -> assertEquals(2, phases.count { it == "installed" })
                "rollback" -> {
                    assertFalse(manager.safeToResume)
                    assertTrue(manager.pendingImport)
                    assertFalse(bridge.smartReady(local.absolutePath))
                    val replacement = ConfigBackupManager(service, prefs, false)
                    assertTrue(replacement.recoverInterruptedImport())
                    assertFalse(replacement.pendingImport)
                    assertTrue(replacement.recoverInterruptedImport())
                }
                "remapped" -> {
                    assertTrue(manager.unsafeImport)
                    assertFalse("published" in phases)
                }
            }
            assertEquals(pending, recovery.all)
            assertEquals(Constants.BTNSTATE_FORCE_STOP, prefs.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, -1))
            bridge.stopAll()
            if (fault == "success") {
                assertFalse(prefs.getString(ConditionalPauses.CONFIG_EPOCH, null) == "original attribution")
            } else {
                assertEquals(oldConfig, Constants.getConfigFile(app).readText())
                assertEquals("original attribution", prefs.getString(ConditionalPauses.CONFIG_EPOCH, null))
            }
            live.forEach { assertEquals(if (fault == "success") "archived" else "original", it.readText()) }
            assertEquals(if (fault == "success") null else "original", prefs.getString("theme", null))
            provider.rejectWrites = false
            rebuilt.setSmartSleeping(true)
            rebuilt.startAll()
            assertTrue(rebuilt.prepareSmartStart())
            assertEquals(setOf("B"), provider.files.keys)
            assertEquals("from remote", b.readText())
            assertEquals(ContentHasher.sha256(b), ContentHasher.sha256(provider.files.getValue("B").byteInputStream()))
            assertFalse(a.exists())
            assertTrue(changes.isEmpty())
            assertTrue(rebuilt.verifySmartIdle())
            rebuilt.stopAll()
            rebuilt.startAll()
            assertTrue(rebuilt.prepareSmartStart())
            assertTrue(rebuilt.verifySmartIdle())
            assertEquals(mapOf("B" to "from remote"), provider.files)
            assertFalse(a.exists())
            assertEquals("from remote", b.readText())
            assertTrue(changes.isEmpty())
        } finally {
            bridge.stopAll()
            rebuilt.stopAll()
            rebuilt.unregister(local.absolutePath)
        }
    }

    @Test
    fun unavailableOrTransientlyEmptyProviderNeverDeletesBeforeImportOrAfterResume() = runTest {
        val bridge = SafBridge(context, StandardTestDispatcher(testScheduler)) { provider }
        val local = File(bridge.register(uri))
        val copy = File(local, "keep.txt")
        provider.files[copy.name] = "intact"
        bridge.setSmartSleeping(true)
        bridge.startAll()
        try {
            assertTrue(bridge.prepareSmartStart())
            provider.throwOnScan = true
            assertFalse(bridge.verifySmartIdle())
            assertTrue(bridge.smartFailed)
            assertEquals("intact", copy.readText())
            provider.throwOnScan = false
            provider.emptyOnce = true
            val check = async { bridge.verifySmartIdle() }
            runCurrent()
            assertTrue(bridge.smartBusy)
            assertEquals("intact", copy.readText())
            assertTrue(check.await())
            provider.emptyOnce = true
            val interrupted = async { bridge.verifySmartIdle() }
            runCurrent()
            val resume = bridge.pauseForConfigImport()
            assertFalse(interrupted.await())
            advanceTimeBy(10_000)
            assertEquals("intact", copy.readText())
            bridge.resumeAfterConfigImport(resume)
            assertTrue(bridge.prepareSmartStart())
            assertEquals("intact", copy.readText())
        } finally {
            bridge.stopAll()
            bridge.unregister(local.absolutePath)
        }
    }

    @Test
    fun customMarkerBindsRecoveryToTheSameTreeAndPhysicalMirror() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val original = SafBridge(context, dispatcher) { provider }
        val path = original.register(uri)
        val root = File(path)
        val marker = File(root, ".stfolder/special")
        marker.parentFile!!.mkdirs()
        marker.writeText("test")
        Constants.getConfigFile(context).writeText(
            """<configuration><folder id="test" path="$path"><markerName>.stfolder/special</markerName></folder></configuration>"""
        )
        provider.files["A"] = "original"
        original.setSmartSleeping(true)
        original.startAll()
        val replacement = SafBridge(context, dispatcher) { provider }
        val displaced = File(root.parentFile, "original-mirror")
        try {
            assertTrue(original.prepareSmartStart())
            assertFalse(original.safeWhileUnavailable(path, ".stfolder"))
            assertTrue(original.safeWhileUnavailable(path, ".stfolder/special"))
            assertTrue(original.safeWhileUnavailable(path))
            assertTrue(File(root, "A").delete())
            File(root, "B").writeText("pending")
            provider.rejectWrites = true
            assertFalse(original.verifySmartIdle())
            original.stopAll()
            val hidden = File(marker.parentFile, "invisible")
            assertTrue(marker.renameTo(hidden))
            replacement.setSmartSleeping(true)
            replacement.startAll()
            provider.rejectWrites = false
            assertFalse(replacement.prepareSmartStart())
            assertEquals(mapOf("A" to "original"), provider.files)
            assertEquals("pending", File(root, "B").readText())
            assertTrue(hidden.renameTo(marker))
            assertTrue(root.renameTo(displaced))
            marker.parentFile!!.mkdirs()
            marker.writeText("different")
            assertFalse(replacement.prepareSmartStart())
            assertEquals(mapOf("A" to "original"), provider.files)
            assertTrue(root.deleteRecursively())
            assertTrue(displaced.renameTo(root))
            replacement.reauthorize(path, uri)
            assertTrue(replacement.prepareSmartStart())
            assertTrue(replacement.verifySmartIdle())
            assertEquals(mapOf("B" to "pending"), provider.files)
            assertFalse(File(root, "A").exists())
        } finally {
            original.stopAll()
            replacement.stopAll()
            replacement.unregister(path)
            displaced.deleteRecursively()
        }
    }

    @Test
    fun failingWriteDoesNotInvalidateOtherTreeOrRepeatVerifiedDeletion() = runTest {
        val other = Uri.parse("content://fake.documents/tree/other")
        context.contentResolver.takePersistableUriPermission(other, flags)
        val second = TestTree()
        val bridge = SafBridge(context, StandardTestDispatcher(testScheduler)) { if (it == uri) provider else second }
        val one = bridge.register(uri)
        val two = bridge.register(other)
        provider.files["A"] = "baseline"
        bridge.setSmartSleeping(true)
        bridge.startAll()
        try {
            assertTrue(bridge.prepareSmartStart())
            File(one, ".stfolder").mkdirs()
            File(two, ".stfolder").mkdirs()
            assertTrue(File(one, "A").delete())
            File(one, "B").writeText("pending")
            File(two, "C").writeText("healthy")
            provider.rejectOnlyFiles = true
            assertFalse(bridge.verifySmartIdle())
            assertTrue(provider.files.isEmpty())
            assertEquals(mapOf("C" to "healthy"), second.files)
            assertFalse(bridge.verifySmartIdle())
            assertFalse(bridge.writebackConfirmed(one))
            assertTrue(bridge.writebackConfirmed(two))
            provider.rejectOnlyFiles = false
            assertFalse(bridge.verifySmartIdle())
            assertTrue(bridge.verifySmartIdle())
            assertTrue(bridge.writebackConfirmed(one))
            assertEquals(mapOf("B" to "pending"), provider.files)
            assertEquals(1, provider.deletes)
            assertEquals(1, second.writes)
        } finally {
            bridge.stopAll()
            bridge.unregister(one)
            bridge.unregister(two)
        }
    }

    @Test
    fun retiredPassCannotCommitOrPublishAndRepeatedEmptyResultsCannotWipeMirror() = runTest {
        val bridge = SafBridge(context, StandardTestDispatcher(testScheduler)) { provider }
        val path = bridge.register(uri)
        provider.files["A"] = "original"
        bridge.setSmartSleeping(true)
        bridge.startAll()
        try {
            assertTrue(bridge.prepareSmartStart())
            File(path, ".stfolder").mkdirs()
            val changes = mutableListOf<String>()
            bridge.onForwardedDirChanged = { changes += it }
            val store = SharedPreferencesSnapshotStore((context as SyncthingApp).preferences)
            val before = store.loadBridge(SafBridge.hashOf(uri))
            provider.files.clear()
            assertFalse(bridge.verifySmartIdle())
            assertEquals("original", File(path, "A").readText())
            assertEquals(before, store.loadBridge(SafBridge.hashOf(uri)))
            provider.files["A"] = "new bytes"
            provider.beforeRead = { bridge.pauseForConfigImport() }
            assertFalse(bridge.verifySmartIdle())
            runCurrent()
            assertEquals(before, store.loadBridge(SafBridge.hashOf(uri)))
            assertTrue(changes.isEmpty())
            assertTrue(bridge.awaitImportBoundary())
            bridge.resumeAfterConfigImport(true)
            assertTrue(bridge.prepareSmartStart())
            assertEquals("new bytes", File(path, "A").readText())
            assertEquals(listOf(path), changes)
        } finally {
            bridge.stopAll()
            bridge.unregister(path)
        }
    }

    private class TestTree : SafTree {
        val files = mutableMapOf<String, String>()
        var scans = 0
        var rejectWrites = false
        var rejectOnlyFiles = false
        var deletes = 0
        var writes = 0
        var beforeRead: (() -> Unit)? = null
        var throwOnScan = false
        var emptyOnce = false

        override fun scan(): Map<String, SafBridge.NodeInfo> {
            scans++
            if (throwOnScan) throw IOException("Unavailable")
            if (emptyOnce) {
                emptyOnce = false
                return emptyMap()
            }
            return files.mapValues { (_, data) -> SafBridge.NodeInfo(false, data.length.toLong(), 0) }
        }

        override fun open(path: String): InputStream? {
            beforeRead?.also { beforeRead = null }?.invoke()
            return files[path]?.byteInputStream()
        }

        override fun createDir(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean =
            error("Fixture has no subdirectories")

        override fun writeFile(
            path: String,
            data: InputStream,
            sourceInfo: SafBridge.NodeInfo,
            expectedTarget: SafBridge.NodeInfo?,
        ): Boolean {
            writes++
            if (rejectWrites || rejectOnlyFiles) return false
            val bytes = data.readBytes()
            if (ContentHasher.sha256(bytes.inputStream()) != sourceInfo.contentHash) return false
            files[path] = bytes.decodeToString()
            return true
        }

        override fun delete(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean {
            deletes++
            if (rejectWrites) return false
            files.remove(path)
            return true
        }
    }
}
