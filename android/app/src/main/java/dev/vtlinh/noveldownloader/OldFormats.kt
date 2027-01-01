package dev.vtlinh.noveldownloader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/* Brings what older builds left behind into today's form, then counts what is
   still in an old one, so the code that reads it can go once that is known to
   be zero. No chapter is renamed, moved or deleted. Names today's build writes
   are counted beside the old ones, as what those are measured against. Two
   lines of totals go into the update log, with no title, name or address in
   them. Delete this with the code that reads the old forms. */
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

    /* The folders that may be recorded for novels without one. `guess` is the
       name a novel's title gives, and a folder by that name can still be
       another novel's: it has to be there, with nobody else claiming it. The
       caller also checks that the novel's own chapters are inside, since
       recording the wrong folder would hand over another novel's. */
    fun unclaimedFolders(
        guess: Map<String, String>,
        recorded: Set<String>,
        onDisk: Set<String>,
        ownerOf: (String) -> String?,
    ): Map<String, String> {
        val wanted = guess.values.groupingBy { it }.eachCount()
        return guess.filter { (slug, name) ->
            val owner = ownerOf(name)
            name in onDisk && name !in recorded && wanted[name] == 1 && !Documents.isReservedDir(name) &&
                (owner == null || Ownership.normKey(owner) == Ownership.normKey(slug))
        }
    }

    /* Whether a folder's documents include one a novel's chapters were saved
       as. Compressing a chapter adds .gz to its document without the saved
       location being told. */
    fun holdsAny(inside: List<String>, saved: List<String>): Boolean {
        val here = inside.mapTo(HashSet()) { it.removeSuffix(".gz") }
        return saved.any { it.removeSuffix(".gz") in here }
    }

    /* The first builds' "documents" folder can take today's name when there is
       no folder by that name yet and it holds only documents. One with anything
       else in it may be the user's own. */
    fun mayRenameDocuments(dirs: List<String>, inside: List<Pair<String, Boolean>>): Boolean =
        Documents.LEGACY_DIR in dirs && dirs.none { it.equals(Documents.DIR, ignoreCase = true) } &&
            inside.isNotEmpty() && inside.all { (name, isDir) -> !isDir && Documents.stemOf(name) != null }

    /* Blocks on the disk for as long as the library is big, so never on the
       main thread. One line whatever happens: a count that failed on every
       start would push the update steps out of the log. */
    @Synchronized
    fun countOncePerVersion(context: Context) {
        val prefs = context.appPrefs
        val folder = prefs.libraryFolder ?: return
        val version = Updater.currentVersionCode(context)
        if (prefs.getLong(DONE_KEY, 0) == version || !Saf.hasGrant(context.contentResolver, folder)) return
        fun step(what: String, totals: () -> List<Pair<String, Int>>) = UpdateLog.add(
            context,
            "$what: " + try {
                totals().joinToString(" ") { (k, v) -> "$k=$v" }
            } catch (e: Exception) {
                "failed (${e.javaClass.simpleName}: ${e.stackTrace.firstOrNull()?.methodName})"
            },
        )
        step("Converted") { convert(context, folder) }
        step("Old formats") { count(context, folder) }
        prefs.edit().putLong(DONE_KEY, version).apply()
    }

    private fun docId(uri: String): String? =
        try { DocumentsContract.getDocumentId(Uri.parse(uri)) } catch (e: Exception) { null }

    private fun convert(context: Context, folder: String): List<Pair<String, Int>> {
        val cr = context.contentResolver
        val treeUri = Uri.parse(folder)
        val store = DownloadStore.of(context)
        fun list(docId: String) = Saf.children(cr, treeUri, docId, includeSize = false)
        val dirs = list(Saf.rootId(treeUri)).filter { it.isDir }

        val documents = dirs.firstOrNull { it.name == Documents.LEGACY_DIR }
        val renamed = documents != null &&
            mayRenameDocuments(dirs.map { it.name }, list(documents.docId).map { it.name to it.isDir }) &&
            Saf.rename(cr, treeUri, documents.docId, Documents.DIR) != null

        val (known, unknown) = store.diskCaches(folder).partition { store.dirNameFor(folder, it.slug) != null }
        val byName = dirs.associate { it.name to it.docId }
        val unclaimed = unclaimedFolders(
            unknown.associate { it.slug to it.dirName },
            known.mapTo(HashSet()) { it.dirName },
            byName.keys,
        ) { store.slugOwningName(folder, it) }
        var recorded = 0
        for ((slug, name) in unclaimed) {
            val inside = Saf.childrenOrNull(cr, treeUri, byName.getValue(name), includeSize = false) ?: continue
            val saved = store.get(folder, slug).values.filter { it.isNotEmpty() }.mapNotNull(::docId)
            if (holdsAny(inside.map { it.docId }, saved) && store.recordFoundDir(folder, slug, name)) recorded++
        }
        return listOf("documents" to if (renamed) 1 else 0, "folderNames" to recorded, "folderNamesLeft" to unknown.size - recorded)
    }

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
        val source = ArrayList<Map<String, Int>>()
        var bookFiles = 0
        val english = ArrayList<Map<String, Int>>()
        var unread = 0   // or a folder that would not open reads as a zero
        var scenes = 0
        var others = 0   // not a novel's folder on record, so not looked into
        for (d in dirs) {
            if (!CompressWalk.includeNovelDir(d.name, owned)) { others++; continue }
            val kids = list(d.docId)
            if (kids == null) { unread++; continue }
            val files = kids.filter { !it.isDir }.map { it.name }
            if (d.name in bookDirs) bookFiles += files.count(ChapterName::isStored) else source.add(names(files))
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
                "bookFiles" to bookFiles,
                "scenes" to scenes,
                "documents" to dirs.count { it.name == Documents.LEGACY_DIR },
            ) + store.oldFormatRows(folder)
    }
}
