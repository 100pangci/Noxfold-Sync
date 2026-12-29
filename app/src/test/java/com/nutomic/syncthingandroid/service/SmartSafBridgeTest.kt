package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Uses the production scheduler, merge, commit gate and private files with an isolated SAF tree. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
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
            assertTrue(bridge.prepareSmartStart())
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
            bridge.stopAll()
            context.contentResolver.releasePersistableUriPermission(uri, flags)
            recreated.setSmartSleeping(true)
            recreated.startAll()
            assertFalse(recreated.prepareSmartStart())
            assertTrue(recreated.smartFailed)
            provider.rejectWrites = false
            grant()
            recreated.reauthorize(local.absolutePath, uri)
            assertTrue(recreated.prepareSmartStart())
            assertFalse(recreated.smartFailed)
            assertEquals("remote", provider.files["received.txt"])
            assertFalse(provider.files.containsKey("to-delete.txt"))
            assertTrue(recreated.verifySmartIdle())
        } finally {
            bridge.stopAll()
            recreated.stopAll()
            recreated.unregister(local.absolutePath)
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

    private class TestTree : SafTree {
        val files = mutableMapOf<String, String>()
        var scans = 0
        var rejectWrites = false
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

        override fun open(path: String): InputStream? = files[path]?.byteInputStream()

        override fun createDir(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean =
            error("Fixture has no subdirectories")

        override fun writeFile(
            path: String,
            data: InputStream,
            sourceInfo: SafBridge.NodeInfo,
            expectedTarget: SafBridge.NodeInfo?,
        ): Boolean {
            if (rejectWrites) return false
            val bytes = data.readBytes()
            if (ContentHasher.sha256(bytes.inputStream()) != sourceInfo.contentHash) return false
            files[path] = bytes.decodeToString()
            return true
        }

        override fun delete(path: String, expectedTarget: SafBridge.NodeInfo?): Boolean {
            if (rejectWrites) return false
            files.remove(path)
            return true
        }
    }
}
