package dev.vtlinh.noveldownloader

/* The chapters saved into each novel since its listing last changed in any
   other way — so the chapter list, open while that novel downloads, can fold
   in what arrived instead of walking the folder again to find out.

   Every saved chapter drops the cached listing (DownloadStore.add), so the
   open list's refresh every 5 seconds used to list the novel's whole folder
   and its translated/ folder over SAF, resolve and sort them, and write the
   cache back — thousands of provider rows per tick on a long novel, for the
   length of the download, to learn the handful of names the engine itself
   had just saved and could simply have said.

   Only an overlay for a screen that is open. Nothing here is persisted, and
   the listing cache is never written from it: a name recorded here was
   saved, but it is not a walk of the folder, and the cache has to be one.
   Anything else that changes a listing — a new order, a rename, a removal, a
   compress pass, adopted files — moves the novel's generation on, and a
   screen holding a listing from an older generation walks again. */
object LiveSaves {

    class Snapshot(val generation: Long, val total: Int, val added: List<String>)

    private val lock = Any()
    private val names = HashMap<String, ArrayList<String>>()
    private val generations = HashMap<String, Long>()
    /* One library-wide counter, added to every novel's — the shape of
       DownloadStore.chapterListEpoch, and for its reason: moving on only the
       novels already in the map would miss one this process has never seen,
       which a screen can still be holding a listing for. */
    private var generationAll = 0L

    private fun key(folder: String, slug: String) = "$folder\u0000$slug"

    fun added(folder: String, slug: String, name: String) {
        synchronized(lock) { names.getOrPut(key(folder, slug)) { ArrayList() }.add(name) }
    }

    fun reset(folder: String, slug: String) {
        synchronized(lock) {
            val k = key(folder, slug)
            names.remove(k)
            generations[k] = (generations[k] ?: 0L) + 1
        }
    }

    fun resetAll() {
        synchronized(lock) {
            names.clear()
            generationAll++
        }
    }

    /* The names from `from` on, clamped to what there is. */
    fun snapshot(folder: String, slug: String, from: Int = 0): Snapshot = synchronized(lock) {
        val k = key(folder, slug)
        val list = names[k] ?: emptyList<String>()
        val start = from.coerceIn(0, list.size)
        Snapshot(
            (generations[k] ?: 0L) + generationAll,
            list.size,
            ArrayList(list.subList(start, list.size)),
        )
    }
}
