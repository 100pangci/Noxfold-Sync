package com.nutomic.syncthingandroid.service

import android.content.ContentResolver
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

/** Exercise the production ContentResolver and DocumentFile adapter against a private provider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [DocumentsResolver::class])
class SafDocumentsProviderTest {
    @get:Rule val fixture = TemporaryFolder()

    @Test
    fun loadingAndErrorCursorsCannotActAsDeletionEvidence() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val authority = "test.smart.documents"
        val provider = FixtureProvider(fixture.root)
        provider.attachInfo(context, ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
            applicationInfo = context.applicationInfo
        })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val uri = DocumentsContract.buildTreeDocumentUri(authority, "fixture")
        val saf = DocumentFileSafTree(context, uri)
        fixture.newFile("item.bin").writeText("synthetic")
        assertEquals(9L, saf.scan().getValue("item.bin").size)
        assertEquals("synthetic", saf.open("item.bin")!!.bufferedReader().use { it.readText() })

        provider.status = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
        assertThrows(IOException::class.java) { saf.scan() }
        provider.status = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "unavailable") }
        assertThrows(IOException::class.java) { saf.scan() }
        provider.status = null
        assertEquals(setOf("item.bin"), saf.scan().keys)
    }

    /** Root with flat synthetic documents only. Never registered in the app manifest. */
    private class FixtureProvider(private val folder: File) : DocumentsProvider() {
        var status: Bundle? = null
        override fun onCreate() = true

        override fun queryRoots(projection: Array<out String>?): Cursor =
            MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))

        override fun isChildDocument(parentDocumentId: String, documentId: String) =
            parentDocumentId == "fixture" && folder.list()?.contains(documentId) == true

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
            documents(projection, listOf(resolve(documentId)))

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            check(parentDocumentId == "fixture")
            val extras = status
            return if (extras != null) {
                documents(projection, emptyList()).apply { setExtras(extras) }
            } else {
                documents(projection, folder.listFiles()!!.toList())
            }
        }

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?,
        ): ParcelFileDescriptor = ParcelFileDescriptor.open(resolve(documentId), ParcelFileDescriptor.MODE_READ_ONLY)

        private fun resolve(id: String): File {
            if (id == "fixture") return folder
            if (!isChildDocument("fixture", id)) throw FileNotFoundException()
            return File(folder, id)
        }

        private fun documents(projection: Array<out String>?, entries: List<File>): MatrixCursor {
            val columns = projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
            val result = MatrixCursor(columns)
            for (item in entries) {
                val row = result.newRow()
                for (column in columns) {
                    row.add(when (column) {
                        Document.COLUMN_DOCUMENT_ID -> if (item == folder) "fixture" else item.name
                        Document.COLUMN_DISPLAY_NAME -> item.name
                        Document.COLUMN_MIME_TYPE -> if (item.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                        Document.COLUMN_SIZE -> item.length()
                        Document.COLUMN_LAST_MODIFIED -> item.lastModified()
                        else -> null
                    })
                }
            }
            return result
        }
    }
}

// Android forwards the legacy ContentResolver call to the Bundle overload on API 26+.
// Robolectric calls the five-argument provider API directly, which DocumentsProvider rejects.
@Implements(ContentResolver::class)
class DocumentsResolver : ShadowContentResolver() {
    @Implementation
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        if (uri.authority == "test.smart.documents") {
            return ShadowContentResolver.getProvider(uri)?.query(uri, projection, Bundle.EMPTY, null)
        }
        return super.query(uri, projection, selection, selectionArgs, sortOrder)
    }
}
