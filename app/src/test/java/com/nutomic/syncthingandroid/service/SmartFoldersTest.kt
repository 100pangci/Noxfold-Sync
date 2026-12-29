package com.nutomic.syncthingandroid.service

import android.os.FileObserver
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.TemporaryFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class SmartFoldersTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun mergeOnlyCollapsesTheNoisyFolder() {
        val ranges = ScanRanges()
        repeat(1000) { ranges.add("one", "a/$it") }
        repeat(1000) { ranges.add("two", "b") }
        assertEquals(mapOf("one" to listOf(null), "two" to listOf("b")), ranges.drain())
        assertFalse(ranges.isNotEmpty)
    }

    @Test fun indexEventsOnlyCoverQueuedExactPaths() {
        var now = 0L
        val ranges = ScanRanges({ now }, { now })
        ranges.add("one", "old")
        ranges.add("one", "new")
        ranges.add("two", "new")
        ranges.add("three", "")
        ranges.add("four", "whole")
        now = 20
        ranges.indexed("one", sequenceOf("new"), 10)
        ranges.indexed("two", sequenceOf("new"), 10)
        ranges.add("two", "new")
        ranges.indexed("three", sequenceOf("one", "two"), 10)
        ranges.indexed("four", sequenceOf("whole"), 10)
        assertEquals(mapOf("one" to listOf("old"), "two" to listOf("new"), "three" to listOf(null)), ranges.drain())
    }

    @Test fun deepMovesBatchNoiseRootRecreationAndLateEvents() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val root = tmp.newFolder("base").canonicalFile
        val leaf = root.resolve("a/b").apply { mkdirs() }
        root.resolve(".stversions").mkdir()
        val cache = root.resolve("cache").apply { mkdir() }
        val callbacks = mutableMapOf<File, (Int, String?) -> Unit>()
        val factory = DirectoryWatchFactory { directory, callback ->
            object : DirectoryWatch {
                override fun start() { callbacks[directory] = callback }
                override fun stop() { callbacks.remove(directory) }
            }
        }
        val batches = mutableListOf<Map<String, List<String?>>>()
        val watches = SmartFolders(backgroundScope, listOf(cache), factory, io, io) { batches.add(it) }
        watches.watch(mapOf("id" to root.path))!!.join()
        assertTrue(leaf in callbacks)
        assertFalse(cache in callbacks)
        assertFalse(root.resolve(".stversions") in callbacks)
        val event = callbacks.getValue(leaf)
        event(FileObserver.CREATE, ".syncthing.part.tmp")
        event(FileObserver.CLOSE_WRITE, "../outside")
        event(FileObserver.MODIFY, "partial")
        advanceTimeBy(300)
        assertTrue(batches.isEmpty())
        event(FileObserver.MOVED_FROM, "old")
        event(FileObserver.MOVED_TO, "new")
        assertTrue(watches.hasUndelivered)
        assertFalse(watches.releaseAfterHandoff(10f, 60_000))
        advanceTimeBy(300)
        assertFalse(watches.hasUndelivered)
        assertEquals(listOf("a/b/old", "a/b/new"), batches.single()["id"])
        leaf.resolve("child").mkdir()
        event(FileObserver.CREATE or 0x40000000, "child")
        repeat(1000) { event(FileObserver.CLOSE_WRITE, "item-$it") }
        advanceTimeBy(300)
        assertTrue(leaf.resolve("child") in callbacks)
        assertEquals(2, batches.size)
        assertEquals(listOf(null), batches.last()["id"])
        event(FileObserver.DELETE_SELF, null)
        advanceTimeBy(300)
        assertFalse(leaf in callbacks)
        callbacks.getValue(root)(FileObserver.CLOSE_WRITE, ".stignore")
        advanceTimeBy(300)
        assertEquals(listOf(null), batches.last()["id"])
        val parent = callbacks.getValue(root.parentFile!!)
        parent(FileObserver.MOVED_FROM, "base")
        advanceTimeBy(300)
        assertFalse(root in callbacks)
        parent(FileObserver.MOVED_TO, "base")
        advanceTimeBy(300)
        assertTrue(leaf in callbacks)
        assertFalse(watches.releaseAfterHandoff(180f, 60_000))
        callbacks.getValue(leaf)(FileObserver.CLOSE_WRITE, "during-long-transfer")
        advanceTimeBy(300)
        assertEquals(listOf("a/b/during-long-transfer"), batches.last()["id"])
        val before = batches.size
        assertTrue(watches.releaseAfterHandoff(10f, 60_000))
        runCurrent()
        event(FileObserver.CREATE, "late")
        advanceTimeBy(300)
        assertTrue(callbacks.isEmpty())
        assertEquals(before, batches.size)
    }

    @Test fun delayedIndexOfV1CannotCancelV2WithTheSamePath() {
        val ranges = ScanRanges()
        ranges.add("camera", "burst/frame")
        ranges.add("camera", "burst/frame")
        ranges.indexed("camera", sequenceOf("burst/frame"))
        assertEquals(mapOf("camera" to listOf("burst/frame")), ranges.drain())
    }


    @Test fun scanBoundaryMustPostdateLatestWriteAndClockJumpsFallBackToTargetedScan() {
        var now = 1L
        var uptime = now
        val ranges = ScanRanges({ now }, { uptime })
        ranges.add("a", "frame")
        now = 20
        uptime = now
        ranges.add("a", "frame")
        ranges.indexed("a", sequenceOf("frame"), 10)
        assertTrue(ranges.isNotEmpty)
        now = 25
        uptime = now
        ranges.add("a", "replacement")
        ranges.indexed("a", sequenceOf("frame","replacement"), 23)
        assertEquals(mapOf("a" to listOf("replacement")), ranges.drain())
        ranges.add("a", "second")
        now += 60_000
        ranges.indexed("a", sequenceOf("second"), now - 1)
        assertTrue(ranges.isNotEmpty)
    }

}
