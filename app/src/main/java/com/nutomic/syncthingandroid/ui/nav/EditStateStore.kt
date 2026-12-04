package com.nutomic.syncthingandroid.ui.nav

/**
 * Holds per-route draft/edit state OUTSIDE the Navigation 3 entry composition.
 *
 * Why this exists: Navigation 3 (1.1.3) only composes the top entry and
 * disposes entries covered by another route, so any `remember {}` state inside
 * an entry is destroyed when the user navigates deeper (e.g. from a folder or
 * device editor to its custom sync conditions screen) - unsaved edits are lost
 * on return. A plain `rememberSaveable` is not a full fix either: NavDisplay
 * never clears its SaveableStateHolder on pop (verified against the 1.1.3
 * bytecode), so drafts saved by it resurrect when the same route is re-opened
 * after the edit session actually ended.
 *
 * Lifecycle: a state object lives exactly as long as its route is on the back
 * stack. The host activity (MainActivity) watches the stack and calls
 * [retainAll] whenever the set of live keys changes, so finishing an edit
 * session (save, discard, delete) always evicts the draft and the next open
 * starts fresh.
 *
 * The factory is called lazily per key; keys are derived from the route
 * arguments by each screen (see folderEditStateKey / deviceEditStateKey).
 *
 * Process death: the map itself is plain memory, so the host activity
 * snapshots every live draft into its saved instance state (see
 * [snapshot] / [restore] and putEditDrafts / restoreEditDrafts in
 * EditDraftPersistence.kt). On restore the drafts are put back before the editors
 * compose, and each editor's one-shot init skips work because its holder is
 * already populated. A draft that fails to encode/decode is dropped and the
 * editor falls back to its normal initialization - persistence is best-effort
 * and must never crash the caller (onSaveInstanceState runs during parcelling).
 */
class EditStateStore<T>(private val factory: () -> T) {

    private val states = mutableMapOf<String, T>()

    fun stateFor(key: String): T = states.getOrPut(key, factory)

    /** Returns an existing route state without creating a new draft. */
    fun stateOrNull(key: String): T? = states[key]

    /** Evicts every state object whose route is no longer on the back stack. */
    fun retainAll(keys: Set<String>) {
        states.keys.retainAll(keys)
    }

    /**
     * Encodes every live draft, keyed by its route key. [encode] returns null
     * for drafts with nothing worth persisting (e.g. an editor that has not
     * loaded its model yet); entries whose encoding throws are silently
     * skipped too: a bug in one draft must not take down the whole saved
     * state.
     */
    fun snapshot(encode: (T) -> String?): Map<String, String> {
        val encoded = LinkedHashMap<String, String>(states.size)
        for ((key, state) in states) {
            val text = runCatching { encode(state) }.getOrNull() ?: continue
            encoded[key] = text
        }
        return encoded
    }

    /**
     * Replaces the whole map with the decoded [encoded] drafts, restoring
     * exactly what [snapshot] produced. Entries whose [decode] throws are
     * dropped (the screen then creates a fresh state through the factory).
     */
    fun restore(encoded: Map<String, String>, decode: (String) -> T) {
        states.clear()
        for ((key, text) in encoded) {
            val state = runCatching { decode(text) }.getOrNull() ?: continue
            states[key] = state
        }
    }
}
