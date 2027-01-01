package dev.vtlinh.noveldownloader

import android.content.Context
import android.net.Uri

/* Counts what older builds left behind, so the code that reads an old form can
   go once it is known to be zero. Changes nothing. Names today's build writes
   are counted beside the old ones, as what those are measured against. Lines
   of totals go into the update log, with no title, name or address in them.
   Delete this with the code that reads the old forms. */
object OldFormats {

    private const val DONE_KEY = "oldFormatsCountedBy"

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
    fun countOncePerVersion(context: Context) {
        val prefs = context.appPrefs
        val folder = prefs.libraryFolder ?: return
        val version = Updater.currentVersionCode(context)
        if (prefs.getLong(DONE_KEY, 0) == version) return FolderListing.sendOnce(context)
        if (!Saf.hasGrant(context.contentResolver, folder)) return
        UpdateLog.add(
            context,
            "Old formats: " + try {
                inWords(count(context, folder))
            } catch (e: Exception) {
                "failed (${e.javaClass.simpleName}: ${e.stackTrace.firstOrNull()?.methodName})"
            },
        )
        prefs.edit().putLong(DONE_KEY, version).apply()
    }

    /* Runs a check of the library, then counts what it left without a page.
       Nothing is said when there was nothing to match before it either, and a
       count that fails never costs the check. */
    suspend fun countingAfter(context: Context, store: DownloadStore, folder: String, check: suspend () -> Unit) {
        counting(context, store, folder, check)
        FolderListing.sendOnce(context)
    }

    private suspend fun counting(context: Context, store: DownloadStore, folder: String, check: suspend () -> Unit) {
        fun left() = try { store.withoutPage(folder) } catch (e: Exception) { null }
        val before = left()
        check()
        val after = left()
        if (before != null && before == after && before.all { it.second == 0 }) return
        UpdateLog.add(context, "After a check: " + (after?.let(::inWords) ?: "failed"))
        if (before != after) {
            context.appPrefs.edit().remove(DONE_KEY).apply()
            countOncePerVersion(context)
        }
        UpdateLog.send(context)
    }

    /* One novel's chapters told apart by their headings, in totals. */
    fun logMatching(
        context: Context, files: Int, tried: Int, unread: Int, matched: Int, hasPage: Int, why: Map<String, Int>,
    ) = logMatching(
        context,
        listOf("files" to files, "tried" to tried, "unread" to unread, "matched" to matched, "hasPage" to hasPage) +
            why.toList(),
    )

    /* chapters without a page whose headings were never looked at */
    fun logNotRead(context: Context, why: String, chapters: Int) = logMatching(context, listOf(why to chapters))

    fun logHeldBack(context: Context, files: Int) = logMatching(context, listOf("heldBack" to files))

    /* Every check comes to the same totals for a novel it cannot match, and
       saying them each time would push the update steps out of the log. */
    private fun logMatching(context: Context, totals: List<Pair<String, Int>>) {
        val line = "Matching headings: " + inWords(totals)
        if (UpdateLog.read(context).lineSequence().none { it.endsWith(line) }) UpdateLog.add(context, line)
    }

    private fun inWords(totals: List<Pair<String, Int>>) = totals.joinToString(" ") { (k, v) -> "$k=$v" }

    private fun count(context: Context, folder: String): List<Pair<String, Int>> {
        val cr = context.contentResolver
        val treeUri = Uri.parse(folder)
        val store = DownloadStore.of(context)
        fun list(docId: String) = Saf.childrenOrNull(cr, treeUri, docId, includeSize = false)

        val dirs = checkNotNull(list(Saf.rootId(treeUri))).filter { it.isDir }
        val owned = store.ownedDirNames(folder)
        /* an imported book's files carry their chapter's title to this day */
        val bookDirs = store.novels(folder).filter { ImportedBook.fromFile(it.url) }
            .mapTo(HashSet()) { store.dirNameOrGuess(folder, it.slug, it.title) }
        val novelDirs = store.novels(folder).filter { !ImportedBook.fromFile(it.url) }
            .associateBy { store.dirNameOrGuess(folder, it.slug, it.title) }
        val source = ArrayList<Map<String, Int>>()
        var bookFiles = 0
        val english = ArrayList<Map<String, Int>>()
        var unread = 0   // or a folder that would not open reads as a zero
        var scenes = 0
        var others = 0   // not a novel's folder on record, so only its names are read
        var othersWithChapters = 0
        var otherChapters = 0
        var orphans = 0   // chapters in a folder whose novel is no longer on record
        val notIndexed = ArrayList<Int>()   // chapters in the folder that the index does not hold
        for (d in dirs) {
            if (!CompressWalk.includeNovelDir(d.name, owned)) {
                others++
                val chapters = list(d.docId).orEmpty().count { !it.isDir && ChapterName.isStored(it.name) }
                if (chapters > 0) { othersWithChapters++; otherChapters += chapters }
                continue
            }
            val kids = list(d.docId)
            if (kids == null) { unread++; continue }
            val files = kids.filter { !it.isDir }.map { it.name }
            if (d.name in bookDirs) bookFiles += files.count(ChapterName::isStored) else source.add(names(files))
            val stored = files.filter(ChapterName::isStored).mapTo(HashSet()) { it.removeSuffix(".gz") }
            val novel = novelDirs[d.name]
            if (novel != null) notIndexed.add((stored - Renumber.locatedNames(store.get(folder, novel.slug))).size)
            else if (d.name !in bookDirs) orphans += stored.size
            for (sub in kids.filter { it.isDir }) {
                if (sub.name == Scenes.DIR) scenes++
                if (sub.name != Translations.DIR) continue
                val inside = list(sub.docId)
                if (inside == null) unread++ else english.add(names(inside.map { it.name }))
            }
        }
        fun totals(of: List<Map<String, Int>>, prefix: String) =
            listOf("plain", "zero", "range", "parked", "titled").map { k -> prefix + k to of.sumOf { it[k] ?: 0 } }

        return listOf(
            "folders" to source.size, "enFolders" to english.size, "unread" to unread, "others" to others,
            "othersWithChapters" to othersWithChapters, "otherChapters" to otherChapters, "orphans" to orphans,
            "notIndexed" to notIndexed.sum(), "notIndexedNovels" to notIndexed.count { it > 0 },
        ) +
            totals(source, "") + totals(english, "en-") +
            listOf(
                "bookFiles" to bookFiles,
                "scenes" to scenes,
            ) + store.oldFormatRows(folder, Garbage.all(context.appPrefs))
    }
}
