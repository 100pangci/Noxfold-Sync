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
        val ranges = ScanRanges()
        ranges.add("one", "old")
        ranges.add("one", "new")
        ranges.add("two", "new")
        ranges.add("three", "")
        ranges.add("four", "whole")
        ranges.indexed("one", sequenceOf("new"))
        ranges.indexed("two", sequenceOf("new"))
        ranges.add("two", "new")
        ranges.indexed("three", sequenceOf("one", "two"))
        ranges.indexed("four", sequenceOf("whole"))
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
        assertFalse(watches.releaseAfterHandoff())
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
        val before = batches.size
        assertTrue(watches.releaseAfterHandoff())
        runCurrent()
        event(FileObserver.CREATE, "late")
        advanceTimeBy(300)
        assertTrue(callbacks.isEmpty())
        assertEquals(before, batches.size)
    }
}
