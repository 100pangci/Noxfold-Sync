package com.nutomic.syncthingandroid.ui.nav

import android.os.Bundle

/**
 * Saved-instance-state plumbing for [EditStateStore] drafts (process death).
 *
 * Navigation 3 restores the back stack through rememberSerializable, but the
 * edit drafts live in [EditStateStore], which is plain in-memory state that
 * dies with the process. Each host activity therefore snapshots its store into
 * the saved instance state bundle and restores it in onCreate, before the
 * composition runs: the editors see an already-populated holder and their
 * one-shot init skips reloading the config, so the user's exact draft comes
 * back.
 *
 * The keys are namespaced per activity because MainActivity, FolderActivity
 * and DeviceActivity each save their own bundle.
 *
 * Drafts are stored as one JSON string per route key. Encoding/decoding is
 * best-effort inside [EditStateStore.snapshot] / [EditStateStore.restore]; a
 * draft that fails is dropped and the editor falls back to its normal init.
 */
fun <T> Bundle.putEditDrafts(
    key: String,
    store: EditStateStore<T>,
    encode: (T) -> String?,
) {
    val drafts = store.snapshot(encode)
    if (drafts.isEmpty()) return
    putBundle(key, Bundle().apply {
        for ((routeKey, text) in drafts) putString(routeKey, text)
    })
}

/**
 * Restores drafts previously written by [putEditDrafts]. No-op on a cold
 * start. Replaces the store contents: restore targets a freshly created store.
 */
fun <T> Bundle.restoreEditDrafts(
    key: String,
    store: EditStateStore<T>,
    decode: (String) -> T,
) {
    val bundle = getBundle(key) ?: return
    val drafts = LinkedHashMap<String, String>(bundle.size())
    for (routeKey in bundle.keySet()) {
        bundle.getString(routeKey)?.let { drafts[routeKey] = it }
    }
    store.restore(drafts, decode)
}
