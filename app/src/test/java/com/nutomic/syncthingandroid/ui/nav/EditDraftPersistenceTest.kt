package com.nutomic.syncthingandroid.ui.nav

import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Snapshot/restore behaviour of the saved-instance-state persistence used to
 * survive process death (see EditStateStore and EditDraftPersistence.kt).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EditDraftPersistenceTest {

    private data class Draft(val text: String, val dirty: Boolean = false)

    @Test
    fun snapshotAndRestore_roundTripsEveryLiveDraft() {
        val store = EditStateStore { Draft("") }
        store.restore(
            mapOf("edit:f1" to "a", "create" to "b"),
            { Draft(it, dirty = it == "a") },
        )

        val encoded = store.snapshot { "${it.text}:${it.dirty}" }
        assertEquals(mapOf("edit:f1" to "a:true", "create" to "b:false"), encoded)

        val restored = EditStateStore { Draft("") }
        restored.restore(encoded) { text ->
            val (body, dirty) = text.split(":")
            Draft(body, dirty.toBoolean())
        }
        assertEquals("a", restored.stateFor("edit:f1").text)
        assertEquals(true, restored.stateFor("edit:f1").dirty)
        assertEquals("b", restored.stateFor("create").text)
    }

    @Test
    fun snapshot_skipsDraftsWithNothingToPersist() {
        val store = EditStateStore { Draft("") }
        store.stateFor("edit:f1")
        store.stateFor("create")

        val encoded = store.snapshot { if (it.text.isEmpty()) null else it.text }

        assertEquals(emptyMap<String, String>(), encoded)
    }

    @Test
    fun snapshot_andRestore_dropEntriesWhoseCodecThrows() {
        val store = EditStateStore { Draft("") }
        store.restore(mapOf("good" to "ok", "bad" to "boom"), { Draft(it) })

        val encoded = store.snapshot {
            if (it.text == "boom") error("encode failure") else it.text
        }
        assertEquals(mapOf("good" to "ok"), encoded)

        val restored = EditStateStore { Draft("") }
        restored.restore(encoded) {
            if (it == "bad") error("decode failure") else Draft(it)
        }
        assertEquals("ok", restored.stateFor("good").text)
        // The failed key falls back to the factory instead of carrying junk.
        assertEquals("", restored.stateFor("bad").text)
    }

    @Test
    fun bundleRoundTrip_preservesDraftsAndIgnoresColdStart() {
        val store = EditStateStore { Draft("") }
        store.restore(mapOf("edit:f1" to "hello", "create" to ""), { Draft(it) })

        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val fileId = newEditDraftFileId()
        val outState = Bundle()
        outState.putEditDrafts(context, "drafts", fileId, store) {
            it.text.ifEmpty { null }
        }
        assertNotNull(outState.getString("drafts"))

        val restored = EditStateStore { Draft("") }
        outState.restoreEditDrafts(context, "drafts", fileId, restored) { Draft(it) }
        assertEquals("hello", restored.stateFor("edit:f1").text)
        assertNull(restored.stateOrNull("create"))

        // Cold start: no saved file reference, store stays empty and factory applies.
        val cold = EditStateStore { Draft("cold") }
        Bundle().restoreEditDrafts(context, "drafts", newEditDraftFileId(), cold) { Draft(it) }
        assertEquals("cold", cold.stateFor("edit:f1").text)
        clearEditDraftFile(context, fileId)
    }
}
