package com.nutomic.syncthingandroid.ui.nav

import android.content.Context
import android.os.Bundle
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.isString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.nutomic.syncthingandroid.util.json

/**
 * Process-death persistence for [EditStateStore] drafts.
 *
 * Draft bodies are written atomically to app-private files. The saved-state
 * Bundle contains only the opaque UUID needed to locate each file, avoiding
 * Binder's per-transaction size limit even when an ignore list or config model
 * is unusually large. Codec and file errors are best-effort: a broken snapshot
 * is dropped and the editor falls back to its normal initialization.
 */
fun <T> Bundle.putEditDrafts(
    context: Context,
    key: String,
    fileId: String,
    store: EditStateStore<T>,
    encode: (T) -> String?,
) {
    val file = draftFile(context, fileId) ?: return
    val drafts = store.snapshot(encode)
    if (drafts.isEmpty()) {
        runCatching { file.delete() }
        remove(key)
        return
    }

    val saved = runCatching {
        val body = JsonObject(drafts.mapValues { JsonPrimitive(it.value) }).toString()
        file.baseFile.parentFile?.mkdirs()
        val stream = file.startWrite()
        try {
            stream.write(body.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }.isSuccess
    if (saved || file.baseFile.exists()) putString(key, fileId) else remove(key)
}

/** Restores draft bodies from private storage; the Bundle carries only [fileId]. */
fun <T> Bundle.restoreEditDrafts(
    context: Context,
    key: String,
    fileId: String?,
    store: EditStateStore<T>,
    decode: (String) -> T,
) {
    val referencedId = runCatching { getString(key) }.getOrNull()
    if (referencedId != fileId) return
    val file = draftFile(context, fileId) ?: return
    val encoded = runCatching {
        file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull() ?: return
    val drafts = runCatching {
        json.parseToJsonElement(encoded).jsonObject.mapNotNull { (routeKey, value) ->
            value.takeIf { it is JsonPrimitive && it.isString }
                ?.jsonPrimitive?.contentOrNull?.let { routeKey to it }
        }.toMap()
    }.getOrNull() ?: return
    store.restore(drafts, decode)
}

/** Removes an Activity's saved draft after it finishes permanently. */
fun clearEditDraftFile(context: Context, fileId: String?) {
    draftFile(context, fileId)?.let { runCatching { it.delete() } }
}

/** Stable, saved per-Activity identity; invalid Bundle values never become paths. */
fun newEditDraftFileId(): String = UUID.randomUUID().toString()

fun validEditDraftFileId(value: String?): String? = value?.let {
    runCatching { UUID.fromString(it).toString() }.getOrNull()?.takeIf { parsed -> parsed == it }
}

private fun draftFile(context: Context, fileId: String?): AtomicFile? {
    val safeId = validEditDraftFileId(fileId) ?: return null
    val directory = File(context.filesDir, "edit-drafts")
    return AtomicFile(File(directory, "$safeId.json"))
}
