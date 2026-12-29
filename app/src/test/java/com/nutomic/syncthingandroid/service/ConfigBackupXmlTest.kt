package com.nutomic.syncthingandroid.service

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34])
class ConfigBackupXmlTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun provisionsOnlySelectedPackageFilesAndKeepsTheConfiguredDestination() {
        val relative = "Android/data/org.example.app/files/backup/custom.zip"
        val appFiles = File(tmp.root, "Android/data/org.example.app/files")
        var calls = 0
        val target = ConfigBackupManager.resolveBackupFile(tmp.root, "org.example.app", relative) {
            calls++
            assertTrue(appFiles.mkdirs())
            appFiles
        }
        assertEquals(1, calls)
        assertEquals(File(tmp.root, relative), target)
        assertTrue(ConfigBackupTransactions.writeValidatedAtomically(
            target, write = { it.writeText("fixture") }, validate = { assertEquals("fixture", it.readText()) },
        ))
        assertEquals("fixture", target.readText())
        assertEquals(target, ConfigBackupManager.resolveBackupFile(tmp.root, "org.example.app", relative) { null })
    }

    @Test
    fun sharedAndOtherPackagePathsDoNotProvisionExternalFiles() {
        val default = "backups/syncthing/config.zip"
        listOf(
            null, "", default, "backup/custom.zip",
            "Android/data/org.example.app.plus/files/custom.zip",
            "Android/data/org.example.app/files-extra/custom.zip",
            "Android/data/org.example.app/files/../custom.zip",
        ).forEach { relative ->
            val file = ConfigBackupManager.resolveBackupFile(tmp.root, "org.example.app", relative) {
                error("Unexpected app directory initialization")
            }
            assertEquals(File(tmp.root, relative?.ifEmpty { default } ?: default), file)
        }
    }

    @Test
    fun readsCompleteSyncthingXmlIncludingEscapedValues() {
        val file = tmp.newFile()
        file.writeText(
            """<?xml version="1.0" encoding="UTF-8"?>
               <!-- synthetic input -->
               <configuration version="51">
                   <folder label="A &amp; B" path="test" />
                   <options><name>测试 &amp; &#x20; A</name></options>
                   <label><![CDATA[<example>]]></label>
               </configuration>
            """.trimIndent()
        )
        ConfigBackupManager.validateConfigXml(file)
        file.writeText("  <configuration/>\n")
        ConfigBackupManager.validateConfigXml(file)
    }

    @Test
    fun wellFormedButUnloadableConfigurationsFailPreflightAndOldGuiStillMigrates() {
        val file = tmp.newFile()
        listOf(
            "<configuration/>",
            "<configuration><gui/><options/></configuration>",
            "<configuration><gui><address>127.0.0.1:8384</address></gui><options/></configuration>",
            "<configuration><gui><address>127.0.0.1:8384</address><apikey>x</apikey></gui></configuration>",
            "<configuration><gui><address>broken</address><apikey>x</apikey></gui><options/></configuration>",
        ).forEach { xml ->
            file.writeText(xml)
            ConfigBackupManager.validateConfigXml(file)
            assertThrows(IOException::class.java) { BackupConfig.read(file, requireLoadable = true) }
        }
        file.writeText("""<configuration version="27"><folder id="test" path="/test"/>
            <gui><address>127.0.0.1:8384</address><apikey>x</apikey></gui><options/>
        </configuration>""")
        assertEquals(BackupConfig.Folder("test", "/test", ".stfolder"),
            BackupConfig.read(file, requireLoadable = true).single())
    }

    @Test
    fun malformedAndIncompleteDocumentsAreRejectedBeforeReplacement() {
        val file = tmp.newFile()
        listOf(
            "",
            "<device/>",
            "<configuration xmlns='urn:other'/>",
            "<configuration/><configuration/>",
            "<configuration/>trailing",
            "<configuration><device>",
            "<configuration><device></configuration>",
            "<configuration>&missing;</configuration>",
        ).forEach { xml ->
            file.writeText(xml)
            assertThrows(IOException::class.java) { ConfigBackupManager.validateConfigXml(file) }
        }
    }

    @Test
    fun rejectsDeclarationsAndIncludesBeforeAnyImport() {
        val file = tmp.newFile()
        listOf(
            "<!DOCTYPE configuration><configuration/>",
            "<!DOCTYPE configuration SYSTEM 'urn:synthetic'><configuration/>",
            "<!DOCTYPE configuration [<!ENTITY local 'value'>]><configuration>&local;</configuration>",
            """<configuration xmlns:i="http://www.w3.org/2001/XInclude">
                <i:include href="urn:synthetic"/>
            </configuration>""",
        ).forEach { xml ->
            for (encoding in listOf(Charsets.UTF_8, Charsets.UTF_16)) {
                file.writeBytes(xml.toByteArray(encoding))
                assertThrows(IOException::class.java) { ConfigBackupManager.validateConfigXml(file) }
            }
        }
    }

    @Test
    fun transactionKeepsPreviousFileWhenStagedXmlFailsValidation() {
        val target = tmp.newFile()
        fun install(xml: String) = ConfigBackupTransactions.writeValidatedAtomically(
            target,
            write = { it.writeText(xml) },
            validate = { ConfigBackupManager.validateConfigXml(it) },
        )
        val previous = "<configuration version='51'/>"
        assertTrue(install(previous))
        assertFalse(install("<configuration>"))
        assertEquals(previous, target.readText())
        assertEquals(listOf(target), tmp.root.listFiles()?.toList())
    }
}
