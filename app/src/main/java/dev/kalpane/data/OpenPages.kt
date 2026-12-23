package dev.kalpane.data

/** What happened when the editor's version of a page was saved. */
sealed interface SaveResult {
    data object Saved : SaveResult
    /** The page changed on disk (a pull) and the editor had no edits of its own: show [data] instead. */
    data class Reload(val data: PageData) : SaveResult
    /** The page changed on disk and in the editor. The editor's version was saved; the other one is [copy]. */
    data class Conflict(val copy: PageRef) : SaveResult
    /** The page is no longer on disk and the editor had no unsaved edits. */
    data object Gone : SaveResult
    /** The page is not being edited (any more), so there was nothing to save. */
    data object Ignored : SaveResult
}

/**
 * Guards the pages being edited. A pull may replace a page's files while it is open; saving the
 * editor's older version over them would silently undo the other device's work.
 *
 * Not thread-safe: callers serialize access together with [store].
 */
class OpenPages(private val store: NoteStore) {
    private class Known(val stamp: String?, val data: PageData)
    private val known = HashMap<PageRef, Known>()

    fun open(ref: PageRef): PageData {
        val data = store.open(ref)
        remember(ref, data)
        return data
    }

    /** Stops tracking a page that was renamed, moved to trash or reset; late saves for it are ignored. */
    fun forget(ref: PageRef) { known.remove(ref) }

    fun save(ref: PageRef, data: PageData): SaveResult {
        val before = known[ref] ?: return SaveResult.Ignored
        val edited = !same(data, before.data)
        val now = store.stamp(ref)
        if (now == before.stamp) {
            if (edited) write(ref, data)
            return SaveResult.Saved
        }
        if (now == null) {
            if (!edited) return SaveResult.Gone
            write(ref, data) // An edit wins over a deletion, as in a pull.
            return SaveResult.Saved
        }
        val theirs = store.read(ref)
        if (same(theirs, data)) {
            remember(ref, data)
            return SaveResult.Saved
        }
        if (!edited) return SaveResult.Reload(theirs)
        val copy = store.keepConflictCopy(ref)
        write(ref, data)
        return SaveResult.Conflict(copy)
    }

    private fun write(ref: PageRef, data: PageData) {
        store.write(ref, data)
        remember(ref, data)
    }

    private fun remember(ref: PageRef, data: PageData) { known[ref] = Known(store.stamp(ref), data) }

    private fun same(a: PageData, b: PageData) =
        a.text == b.text && a.canvas.items == b.canvas.items && a.canvas.style == b.canvas.style
}
