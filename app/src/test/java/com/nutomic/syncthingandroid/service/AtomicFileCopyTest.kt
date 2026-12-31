package com.nutomic.syncthingandroid.service

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomicFileCopyTest {

    @Test
    fun directorySwapPreservesUserFilesContainingTempPrefixAndRetainedBridgeBackups() {
        val root = Files.createTempDirectory("atomic-copy-names").toFile()
        try {
            val node = File(root, "node").apply { mkdirs() }
            for (name in listOf("photos.syncthing.notes", "photos~syncthing~notes", ".syncthing.saf-bridge-previous")) {
                val file = File(node, name).apply { writeText("keep") }
                assertFalse(
                    name,
                    AtomicFileCopy.copy(
                        openInput = { "new".byteInputStream() }, target = node, expectedSize = 3,
                        expectedTargetKnown = true, expectedTarget = SafBridge.NodeInfo(isDir = true),
                        backupDir = File(root, "backup"),
                    ),
                )
                assertEquals("keep", file.readText())
                assertTrue(file.delete())
            }
            listOf("photos.syncthing.notes", ".syncthing.item.tmp", "~syncthing~item.tmp",
                ".syncthing.saf-bridge-previous").forEach { File(node, it).writeText("data") }
            assertEquals(setOf("photos.syncthing.notes"), scanForwardedDir(node).keys)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun directorySwapNeverDiscardsVersionHistory() {
        val root = Files.createTempDirectory("atomic-copy-versions").toFile()
        try {
            val node = File(root, "node")
            val history = File(node, ".stversions/item").apply {
                parentFile!!.mkdirs()
                writeText("archived")
            }
            assertFalse(
                AtomicFileCopy.copy(
                    openInput = { "new".byteInputStream() }, target = node, expectedSize = 3,
                    expectedTargetKnown = true, expectedTarget = SafBridge.NodeInfo(isDir = true),
                    backupDir = File(root, "backup"),
                )
            )
            assertEquals("archived", history.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedOpenCopyLengthCheckAndReplaceKeepOldTarget() {
        val root = Files.createTempDirectory("atomic-copy-test").toFile()
        try {
            val target = File(root, "current.txt").apply { writeText("old value") }
            val backups = File(root, "backups")

            assertFalse(
                AtomicFileCopy.copy(
                    openInput = { null }, target = target, expectedSize = 3,
                    backupDir = backups,
                )
            )
            assertEquals("old value", target.readText())

            assertFalse(
                AtomicFileCopy.copy(
                    openInput = { object : InputStream() {
                        private var sent = false
                        override fun read(): Int {
                            if (!sent) {
                                sent = true
                                return 'x'.code
                            }
                            throw IOException("injected disk/stream failure")
                        }
                    } },
                    target = target, expectedSize = 3, backupDir = backups,
                )
            )
            assertEquals("old value", target.readText())

            assertFalse(
                AtomicFileCopy.copy(
                    openInput = { ByteArrayInputStream("short".toByteArray()) },
                    target = target, expectedSize = 8, backupDir = backups,
                )
            )
            assertEquals("old value", target.readText())

            assertFalse(
                AtomicFileCopy.copy(
                    openInput = { ByteArrayInputStream("new".toByteArray()) },
                    target = target, expectedSize = 3, backupDir = backups,
                    replace = { _, _, _ -> false },
                )
            )
            assertEquals("old value", target.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun successfulCopyReplacesOnlyAfterVerification() {
        val root = Files.createTempDirectory("atomic-copy-success").toFile()
        try {
            val target = File(root, "current.txt").apply { writeText("old") }
            val bytes = "complete replacement".toByteArray()
            val success = AtomicFileCopy.copy(
                openInput = { ByteArrayInputStream(bytes) },
                target = target,
                expectedSize = bytes.size.toLong(),
                expectedHash = ContentHasher.sha256(ByteArrayInputStream(bytes)),
                expectedTargetKnown = true,
                expectedTarget = SafBridge.NodeInfo(
                    isDir = false,
                    size = 3,
                    mtime = target.lastModified(),
                ),
                backupDir = File(root, "backups"),
            )

            assertTrue(success)
            assertEquals(String(bytes), target.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun directorySwapRefusesConcurrentChildThenReplacesEmptyDirectory() {
        val root = Files.createTempDirectory("atomic-copy-directory-swap").toFile()
        try {
            val target = File(root, "node").apply { mkdirs() }
            val concurrent = File(target, "concurrent.txt").apply { writeText("keep me") }
            val backups = File(root, "backups")
            val bytes = "replacement file".toByteArray()
            val expectedDir = SafBridge.NodeInfo(isDir = true)

            assertFalse(
                AtomicFileCopy.copy(
                    openInput = { ByteArrayInputStream(bytes) },
                    target = target,
                    expectedSize = bytes.size.toLong(),
                    expectedTargetKnown = true,
                    expectedTarget = expectedDir,
                    backupDir = backups,
                )
            )
            assertEquals("keep me", concurrent.readText())

            assertTrue(concurrent.delete())
            assertTrue(
                AtomicFileCopy.copy(
                    openInput = { ByteArrayInputStream(bytes) },
                    target = target,
                    expectedSize = bytes.size.toLong(),
                    expectedTargetKnown = true,
                    expectedTarget = expectedDir,
                    backupDir = backups,
                )
            )
            assertTrue(target.isFile)
            assertEquals(String(bytes), target.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
