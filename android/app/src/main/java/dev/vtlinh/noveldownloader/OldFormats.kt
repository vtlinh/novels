package dev.vtlinh.noveldownloader

import android.content.Context
import android.net.Uri

/* Counts what the library still holds in forms only older builds wrote, so
   the code that reads each form can go once its count is known to be zero.
   Names today's build writes are counted beside them, as what the old ones
   are measured against. It only looks: no
   file, folder or row is changed. One line of totals goes into the update
   log, with no title, name or address in it. Delete this with that code. */
object OldFormats {

    private const val DONE_KEY = "oldFormatsCounted"

    private val PLAIN = Regex("Chapter \\d+\\.txt")
    private val RANGE = Regex("Chapter \\d+-\\d+\\.txt")
    private val PARKED = Regex("Chapter \\d+(?:-\\d+)? \\(unlisted.*\\.txt")

    /* How many chapter files carry each old shape of name. A chapter kept
       both loose and as .gz counts once. */
    fun names(files: List<String>): Map<String, Int> {
        val chapters = files.filter(ChapterName::isStored).mapTo(HashSet()) { it.removeSuffix(".gz") }
        fun kind(name: String) = when {
            name == "Chapter 0.txt" -> "zero"
            PLAIN.matches(name) -> "plain"
            RANGE.matches(name) -> "range"
            PARKED.matches(name) -> "parked"
            else -> "titled"
        }
        return chapters.groupingBy(::kind).eachCount()
    }

    /* Blocks on the disk for as long as the library is big, so never on the
       main thread. One line whatever happens: a count that failed on every
       start would push the update steps out of the log. */
    @Synchronized
    fun countOnce(context: Context) {
        val prefs = context.appPrefs
        val folder = prefs.libraryFolder ?: return
        if (prefs.getBoolean(DONE_KEY, false) || !Saf.hasGrant(context.contentResolver, folder)) return
        val line = try {
            count(context, folder).joinToString(" ") { (k, v) -> "$k=$v" }
        } catch (e: Exception) {
            "not counted (${e.javaClass.simpleName}: ${e.stackTrace.firstOrNull()?.methodName})"
        }
        UpdateLog.add(context, "Old formats: $line")
        prefs.edit().putBoolean(DONE_KEY, true).apply()
    }

    private fun count(context: Context, folder: String): List<Pair<String, Int>> {
        val cr = context.contentResolver
        val treeUri = Uri.parse(folder)
        val store = DownloadStore.of(context)
        fun list(docId: String) = Saf.childrenOrNull(cr, treeUri, docId, includeSize = false)

        val dirs = checkNotNull(list(Saf.rootId(treeUri))).filter { it.isDir }
        val owned = store.ownedDirNames(folder)
        val source = ArrayList<Map<String, Int>>()
        val english = ArrayList<Map<String, Int>>()
        var unread = 0   // or a folder that would not open reads as a zero
        var scenes = 0
        var others = 0   // not a novel's folder on record, so not looked into
        for (d in dirs) {
            if (!CompressWalk.includeNovelDir(d.name, owned)) { others++; continue }
            val kids = list(d.docId)
            if (kids == null) { unread++; continue }
            source.add(names(kids.filter { !it.isDir }.map { it.name }))
            for (sub in kids.filter { it.isDir }) {
                if (sub.name == Scenes.DIR) scenes++
                if (sub.name != Translations.DIR) continue
                val inside = list(sub.docId)
                if (inside == null) unread++ else english.add(names(inside.map { it.name }))
            }
        }
        fun totals(of: List<Map<String, Int>>, prefix: String) =
            listOf("plain", "zero", "range", "parked", "titled").map { k -> prefix + k to of.sumOf { it[k] ?: 0 } }

        return listOf("folders" to source.size, "unread" to unread, "others" to others) +
            totals(source, "") + totals(english, "en-") +
            listOf(
                "scenes" to scenes,
                "documents" to dirs.count { it.name == Documents.LEGACY_DIR },
                "zipPref" to if (context.appPrefs.contains("zipDownloads")) 1 else 0,
            ) + store.oldFormatRows(folder)
    }
}
