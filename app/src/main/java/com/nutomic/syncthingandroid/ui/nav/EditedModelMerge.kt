package com.nutomic.syncthingandroid.ui.nav

import com.nutomic.syncthingandroid.util.json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Applies fields changed in [edited] since [baseline] onto [latest]. Object
 * fields merge recursively, so unrelated config changes made while an edit
 * draft was suspended are retained. Fields in [preserveLatest] are always
 * taken from the latest object (for example Folder.devices, whose changes are
 * merged separately from the share editor's touched entries).
 */
internal inline fun <reified T> mergeEditedModel(
    baseline: T,
    edited: T,
    latest: T,
    preserveLatest: Set<String> = emptySet(),
): T {
    val baselineJson = json.encodeToJsonElement(baseline)
    val editedJson = json.encodeToJsonElement(edited)
    val latestJson = json.encodeToJsonElement(latest)
    return json.decodeFromJsonElement(
        mergeJson(baselineJson, editedJson, latestJson, preserveLatest)
    )
}

@PublishedApi
internal fun mergeJson(
    baseline: JsonElement,
    edited: JsonElement,
    latest: JsonElement,
    preserveLatest: Set<String>,
): JsonElement {
    if (baseline == edited) return latest
    if (baseline !is JsonObject || edited !is JsonObject || latest !is JsonObject) {
        return edited
    }

    val merged = latest.toMutableMap()
    for (key in baseline.keys + edited.keys) {
        if (key in preserveLatest) continue
        val oldValue = baseline[key]
        val editedValue = edited[key]
        if (oldValue == editedValue) continue
        if (editedValue == null) {
            // With explicitNulls=false, absence represents a nullable field
            // deliberately cleared by the user.
            merged.remove(key)
        } else {
            val latestValue = latest[key]
            merged[key] = if (oldValue != null && latestValue != null) {
                mergeJson(oldValue, editedValue, latestValue, emptySet())
            } else {
                editedValue
            }
        }
    }
    return JsonObject(merged)
}
