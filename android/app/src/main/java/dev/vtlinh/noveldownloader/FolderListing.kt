package dev.vtlinh.noveldownloader

import android.content.Context
import android.net.Uri

/* The names in the library folder, sent once from each phone so leftovers can
   be looked for without it. Linh agreed to this on 2027-01-01: names only,
   never what is in a file. Delete it once both phones' lists have been read.

   Chapters with a plain name are given as runs of numbers; any other file by
   its own name. */
object FolderListing {

    private const val TRIES_KEY = "folderListingTries"
    private const val MAX_TRIES = 5
    private val PLAIN = Regex("Chapter (\\d{1,9})\\.txt")

    /* as many odd names for each folder as fit into what the Worker takes */
    private val NAMES_EACH = listOf(200, 40, 10, 0)

    @Synchronized
    fun sendOnce(context: Context) {
        val prefs = context.appPrefs
        val folder = prefs.libraryFolder ?: return
        val tries = prefs.getInt(TRIES_KEY, 0)
        if (tries >= MAX_TRIES || !Saf.hasGrant(context.contentResolver, folder)) return
        val sent = try {
            val dirs = read(context, folder)
            val texts = NAMES_EACH.map { each -> dirs.joinToString("\n") { it.line(each) } }
            val text = texts.firstOrNull(::fits) ?: generateSequence(texts.last()) { it.take(it.length * 3 / 4) }.first(::fits)
            UpdateLog.postListing(context, text)
        } catch (e: Exception) { false }
        prefs.edit().putInt(TRIES_KEY, if (sent) MAX_TRIES else tries + 1).apply()
        if (!sent && tries + 1 == MAX_TRIES) UpdateLog.add(context, "The folder's names could not be sent.")
    }

    private fun fits(text: String) = UpdateLog.gzip(text).size <= UpdateLog.MAX_SENT

    /* "1-3,7" for 1, 2, 3 and 7 */
    internal fun runs(numbers: Collection<Int>): String {
        val out = ArrayList<IntRange>()
        for (n in numbers.toSortedSet()) {
            val last = out.lastOrNull()
            if (last != null && last.last + 1 == n) out[out.lastIndex] = last.first..n else out.add(n..n)
        }
        return out.joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
    }

    internal class Dir(val name: String, val about: String, files: List<String>) {
        private val plain = files.map { it.removeSuffix(".gz") }.filter(PLAIN::matches)
        private val odd = files.filterNot { PLAIN.matches(it.removeSuffix(".gz")) }

        fun line(namesEach: Int): String {
            val numbers = plain.map { PLAIN.matchEntire(it)!!.groupValues[1].toInt() }
            return "$name | $about | plain ${plain.size}: ${runs(numbers)} | other ${odd.size}: " +
                odd.sorted().take(namesEach).joinToString("; ")
        }
    }

    private fun read(context: Context, folder: String): List<Dir> {
        val cr = context.contentResolver
        val treeUri = Uri.parse(folder)
        val store = DownloadStore.of(context)
        val novels = store.novels(folder).associateBy { store.dirNameOrGuess(folder, it.slug, it.title) }
        val garbage = Garbage.all(context.appPrefs)
        val out = ArrayList<Dir>()
        fun walk(docId: String, name: String, depth: Int) {
            val kids = Saf.childrenOrNull(cr, treeUri, docId)
            if (kids == null) { out.add(Dir(name, "would not open", emptyList())); return }
            val about = if (depth != 1) "" else novels[name]?.let { n ->
                val rows = store.get(folder, n.slug)
                val noPage = rows.keys - store.fileUrls(folder, n.slug).keys
                val noPageNumbers = noPage.mapNotNull { PLAIN.matchEntire(it)?.groupValues?.get(1)?.toInt() }
                "indexed ${Renumber.locatedNames(rows).size}, listed ${n.total}, ordered ${store.chapterOrderCount(folder, n.slug)}, " +
                    "finished ${n.complete}, garbage ${Ownership.normKey(n.slug) in garbage}, " +
                    "no page ${noPage.size}: ${runs(noPageNumbers)}"
            } ?: "not on record"
            /* of a folder that is no novel's: its name, and only what looks like
               a chapter in it */
            val ours = depth != 1 || name in novels
            val files = kids.filter { !it.isDir }.map { it.name }
            if (ours) out.add(Dir(name, about, files))
            else out.add(Dir(name, "$about, files ${files.size}", files.filter(ChapterName::isStored)))
            for (d in kids.filter { it.isDir }) {
                if (ours) walk(d.docId, if (depth == 0) d.name else "$name/${d.name}", depth + 1)
                else out.add(Dir("$name/${d.name}", "not opened", emptyList()))
            }
        }
        walk(Saf.rootId(treeUri), "(library)", 0)
        return out
    }
}
