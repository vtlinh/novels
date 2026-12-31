package dev.vtlinh.noveldownloader

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import org.json.JSONArray

/* One submitted-but-not-yet-collected Message Batch, kept so a batch orphaned
   by an app restart can be recovered on the next run (Anthropic retains
   results 29 days). `files` is the bundle's chapter filenames in order, so a
   result's `n` maps to files[n-1] — but a filename is a POSITION, and the
   listing shifts under it. `urls` is the same list by page, which does not
   move, so a batch collected after a renumber can still be filed correctly.
   Empty for rows written before it was recorded. */
data class PendingBatch(
    val batchId: String,
    val files: List<String>,
    val created: Long,
    val tries: Int,
    val wantTitle: String?,   // non-null on a title-translation batch (custom_id "title")
    val urls: List<String> = emptyList(),
) {
    val size: Int get() = maxOf(files.size, urls.size)

    /* The filename the i-th chapter lives under today, given the index's page
       -> filename map. Null when it can no longer be placed: a recorded page
       that is gone must not fall back to the submitted name, where another
       chapter may sit by now. The name answers only for records with no page. */
    fun nameNow(i: Int, nowNamed: Map<String, String>): String? {
        val url = urls.getOrNull(i)?.takeIf { it.isNotEmpty() }
        return if (url != null) nowNamed[url] else files.getOrNull(i)
    }
}

/* App-private SQLite index of downloaded chapters, keyed by (folder, slug).
   It's a fast cache, NOT the source of truth — the folder on disk is. Each
   row stores the chapter's document URI so existence can be checked in O(1)
   (no directory listing). On a new device / reinstall / copied folder the
   index is simply empty and DownloadEngine rebuilds it from one listing. */
/* one downloaded novel, as shown on the List Novels screen */
data class NovelRec(
    val slug: String,
    val url: String,
    val title: String,
    val author: String,  // "" when unknown
    val started: Long,   // when its download was first started (0 = unknown/legacy)
    val total: Int,      // site chapter count from the last status check (-1 = never checked)
    /* the site has finished it AND every chapter was on disk at the last check */
    val siteComplete: Boolean,
    val diskCount: Int,  // chapters counted on disk at scan time (for unindexed novels)
    val lastDl: Long,    // when it last downloaded (0 = unknown/legacy)
    val lastRead: Long,  // when read-aloud was last started (0 = never)
    /* per-novel settings — see NovelSettingsPanel */
    val autoDownload: Boolean = false,
    /* translate this novel: null follows the app-wide switch */
    val translate: Boolean? = null,
    /* where the last full read of the listing ended, for a check that resumes
       rather than paging through the whole thing (see Resume) */
    val resume: Resume.Point? = null,
    /* novel-page info for the chapter-list header ("" when not yet scraped) */
    val altNames: String = "",
    val genres: String = "",
    val source: String = "",
    val description: String = "",
    val statusLabel: String = "",
    /* TTS language pin: null follows the chapter text, one of Voices.LANGS forces it */
    val ttsLang: String? = null,
    /* the user marked it complete — see DownloadStore.setMarkedComplete */
    val markedComplete: Boolean = false,
    /* the site's readers' rating out of 10: -1 not read yet, 0 none */
    val siteRating: Double = -1.0,
) {
    /* What every caller means by "complete": a hand mark counts exactly
       like the site's. */
    val complete: Boolean get() = siteComplete || markedComplete
}

/* a cached, fully-resolved chapter listing (DownloadStore.chlist): filenames
   in reading order plus each name's source/translated ref, so opening a big
   novel doesn't re-list a 7k-file folder */
class CachedChapterList(
    val ordered: List<String>,
    val source: Map<String, String>,
    val translated: Map<String, String>,
    /* what the folder looked like when this was written, so the next open can
       tell whether anything has ARRIVED since — see Folder.Stamp. Null for a
       listing cached before this was recorded, which counts as stale. */
    val stamp: Folder.Stamp? = null,
)

/* One Slack {hash}.txt post we are waiting on for a chapter image. */
data class ChapterImageReq(
    val folder: String,
    val slug: String,
    val chapter: String,
    val hash: String,
    val threadTs: String,
    val startedAt: Long,
    val looked: Boolean = false,
)

/* Saved chapter picture. `alt` is the Slack file's description —
   empty when the png was adopted from disk or the file had none. */
data class ChapterImage(
    val chapter: String,
    val image: String,
    val alt: String = "",
    val ord: Int = 0,
)

class DownloadStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "downloads.db", null, Schema.VERSION) {

    /* Same file the activities use, so a growth stamp written here is the
       one the Library reads. */
    private val prefs = context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)

    companion object {
        private const val RETAIN_MS = 29L * 24 * 60 * 60 * 1000   // Anthropic keeps batch results 29 days

        private const val NOVEL = "folder=? AND slug=?"

        /* What a chapter has besides its own row, keyed by (folder, slug,
           chapter) — so it has to move and go when the chapter does. */
        internal val PICTURE_TABLES = listOf("chapter_image_req", "chapter_image", "chapter_picture")

        /* One helper for the whole process. Every caller used to build its
           own — dozens of sites, several per call inside hot helpers — and
           each was a fresh SQLiteOpenHelper with its own connection that
           nothing ever closed. Separate connections on one (non-WAL) file can
           meet as "database is locked", which most callers swallow, so a
           read or write could quietly fail. The helper holds nothing but
           the app-wide prefs, so sharing it changes no result. */
        @Volatile private var shared: DownloadStore? = null

        fun of(context: Context): DownloadStore =
            shared ?: synchronized(this) {
                shared ?: DownloadStore(context.applicationContext).also { shared = it }
            }

        /* Process-wide, not per instance: the helper is shared today, but the
           download service, the screens and the image helpers all reach this
           database, and a counter tied to any one helper would miss the clear
           the download service just did. Keyed per novel: a single counter
           meant any chapter saved anywhere in the library invalidated the walk of
           the novel you were looking at, so its listing could never be cached
           while any download ran — a full SAF walk of a 7k-file folder every
           five seconds, thrown away each time. */
        private val chlistEpochs = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private val chlistEpochAll = java.util.concurrent.atomic.AtomicLong(0)

        /* The cached listing's one non-chapter row, holding the folder stamp.
           A negative position, so every query that wants chapters filters it
           out by asking for pos>=0 — as they already did, an earlier meta row
           having lived here before. */
        private const val STAMP_POS = -1

        /* The cached folder size and its stamp, forgotten: the next Library
           pass re-measures the folder. A constant so the statement can run
           against a real SQLite in SchemaTest without this Android class. */
        internal const val FORGET_DISK_BYTES_SQL =
            "UPDATE novels SET disk_bytes=-1, disk_stamp_dir='', disk_stamp_tr='' " +
                "WHERE folder=? AND slug=?"

        private fun epochKey(folder: String, slug: String) = "$folder\u0000$slug"

        /* How many of a novel's cached listing rows are chapters the site's
           order names. Binds folder, slug. One copy for saveChapterList's
           disk_count write and chapterListCount, which must count alike —
           see chapterListCount. */
        private const val LISTED_COUNT_SQL =
            "SELECT COUNT(*) FROM chlist c JOIN chapter_order o " +
                "ON o.folder=c.folder AND o.slug=c.slug AND o.filename=c.name " +
                "WHERE c.folder=? AND c.slug=? AND c.pos>=0"
    }

    /* ---- the shapes nearly every statement here takes ---- */

    private fun exec(sql: String, vararg args: Any?) = writableDatabase.execSQL(sql, args)

    private inline fun <T> rows(
        table: String,
        columns: Array<String>,
        where: String,
        args: Array<String>,
        order: String? = null,
        read: (Cursor) -> T,
    ): List<T> {
        val out = ArrayList<T>()
        readableDatabase.query(table, columns, where, args, null, null, order).use { c ->
            while (c.moveToNext()) out.add(read(c))
        }
        return out
    }

    /* the first row's first column as text; null when there is no such row */
    private fun text(table: String, column: String, where: String, vararg args: String): String? =
        readableDatabase.query(table, arrayOf(column), where, args, null, null, null, "1")
            .use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun int(sql: String, vararg args: String): Int =
        readableDatabase.rawQuery(sql, args).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    private fun updateNovel(folder: String, slug: String, set: String, vararg args: Any?) =
        exec("UPDATE novels SET $set WHERE $NOVEL", *args, folder, slug)

    private fun insertNovelIfMissing(folder: String, slug: String, url: String, title: String, started: Long) =
        exec(
            "INSERT OR IGNORE INTO novels(folder,slug,url,title,started,total,complete) VALUES(?,?,?,?,?,-1,0)",
            folder, slug, url, title, started,
        )

    /* The statements themselves live in Schema, which has no Android in it, so
       they can be run against a real SQLite in a plain JVM test. */
    override fun onCreate(db: SQLiteDatabase) = Schema.create(db::execSQL)

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        Schema.upgrade(oldVersion)

    /* ---- site chapter order (reader sorts by this, not by filename) ---- */

    fun setChapterOrder(folder: String, slug: String, orderedFilenames: List<String>) {
        writableDatabase.transaction {
            delete("chapter_order", NOVEL, arrayOf(folder, slug))
            for ((i, fn) in orderedFilenames.withIndex()) {
                execSQL(
                    "INSERT OR REPLACE INTO chapter_order(folder,slug,filename,ord) VALUES(?,?,?,?)",
                    arrayOf(folder, slug, fn, i),
                )
            }
            /* Bump the epoch too. Deleting the rows without it left a walk
               already in flight passing the staleness check and writing its
               listing — sorted by the order we just replaced — straight back
               over the delete, where nothing would invalidate it again. */
            delete("chlist", NOVEL, arrayOf(folder, slug))   // order changed
            bumpChlistEpoch(folder, slug)
        }
    }

    /* ---- cached resolved chapter listing (chlist) ---- */

    /* Bumped by every clearChapterList. Walking a 7k-file folder over SAF
       takes seconds, and a chapter saved during the walk clears the cache
       BEFORE the walk finishes — so the listing written afterwards is missing
       it, and nothing clears it again once the download ends. The walker
       records this before it starts and hands it back here. */
    /* The per-novel counter PLUS a library-wide one. Bumping only the keys
       already in the map missed every novel that had never been walked in
       this process — including the one being walked right now under an
       implicit 0 — so a compress pass could finish mid-walk and the stale
       listing, full of pre-gzip document ids, was written back anyway. */
    fun chapterListEpoch(folder: String, slug: String): Long =
        (chlistEpochs[epochKey(folder, slug)] ?: 0L) + chlistEpochAll.get()

    fun saveChapterList(
        folder: String,
        slug: String,
        list: CachedChapterList,
        seenEpoch: Long = -1L,
    ) {
        /* -1 means the caller isn't tracking it (nothing changed under them) */
        if (seenEpoch >= 0 && seenEpoch != chapterListEpoch(folder, slug)) return
        writableDatabase.transaction {
            delete("chlist", NOVEL, arrayOf(folder, slug))
            for ((i, name) in list.ordered.withIndex()) {
                execSQL(
                    "INSERT INTO chlist(folder,slug,pos,name,src,tr) VALUES(?,?,?,?,?,?)",
                    arrayOf(folder, slug, i, name, list.source[name] ?: "", list.translated[name] ?: ""),
                )
            }
            /* the stamp rides in the same two columns the chapter rows use for
               their refs — a listing and the folder it was taken from are one
               fact, and splitting them across two tables would let a clear
               remove one and leave the other */
            list.stamp?.let { s ->
                val (dir, tr) = Folder.encodeStamp(s)
                execSQL(
                    "INSERT INTO chlist(folder,slug,pos,name,src,tr) VALUES(?,?,?,?,?,?)",
                    arrayOf(folder, slug, STAMP_POS, "", dir, tr),
                )
            }
            /* this listing is the truest on-disk count — it sees loose AND
               compressed chapters, which the scan/index counters don't — so
               persist it and the Library's x/y stays right. Set it, don't
               raise it: the old `disk_count<?` guard made this a high-water
               mark, so once dedup removed a file the Library went on counting
               it forever and the novel looked more downloaded than it was. */
            /* Count LISTED chapters, not files, whenever the site's order is
               known. The folder listing includes every file the chapter
               pattern matches — kept legacy leftovers, "(unlisted)" parks —
               and counting those as chapters let a novel with 5 extras and 2
               HOLES read as fully downloaded: mayResume then sent it down
               the resumed check, which never runs the rename/dedupe repair
               it needed, the sweep computed missing = 0 so auto-download
               never fired, and with the extras equal to the holes it could
               latch complete and leave every sweep. A novel with no recorded
               order keeps the raw count — there is nothing to compare
               against, and undercounting to zero would be worse. */
            /* ...and a join that matches NOTHING falls back to the raw count.
               Zero overlap is not an empty library — it is a library whose
               files predate the position naming entirely (the legacy title
               suffixes, scan-adopted folders), where the order and the
               folder describe the same book in two vocabularies. Writing 0
               there made a 700-chapter novel read "0 chapters" after one
               status check, and auto-download re-fetched the whole thing. */
            execSQL(
                "UPDATE novels SET disk_count = CASE WHEN (" + LISTED_COUNT_SQL + ") > 0 " +
                    "THEN (" + LISTED_COUNT_SQL + ") " +
                    "ELSE ? END WHERE folder=? AND slug=?",
                arrayOf(folder, slug, folder, slug, list.ordered.size, folder, slug),
            )
            /* Ask AGAIN, inside the transaction. The check at the top runs
               before beginTransaction, so a clear that lands entirely in
               that gap — bump and DELETE both done before our writes start —
               was overwritten by this insert, and nothing would invalidate
               the resurrected listing again. The epoch bump is in-memory and
               immediate, so a second read here closes the window: a clear
               that starts after this point deletes our rows itself. */
            if (seenEpoch >= 0 && seenEpoch != chapterListEpoch(folder, slug)) return   // rolled back
        }
    }

    /* Chapters in the cached resolved listing (counts compressed ones too).

       LISTED chapters, when the site's order is known — the same rule the
       disk_count write in saveChapterList applies, and it has to live in
       BOTH places or it lives in neither: this count is what
       NovelCheck.localCount prefers, so a fix applied only to the disk_count
       column was shadowed by this raw count on every path it was written
       for. A folder listing includes every file the chapter pattern matches
       — kept legacy leftovers, "(unlisted)" parks — and counting those as
       chapters let a novel with extras and HOLES read as fully downloaded:
       mayResume sent it down the resumed check that never runs the
       rename/dedupe repair, the sweep computed missing = 0 so auto-download
       never fired, and with extras equal to holes it latched complete. */
    fun chapterListCount(folder: String, slug: String): Int =
        /* the listed-only count when it counts ANYTHING; the raw count when
           the join matches nothing — zero overlap means the order and the
           folder name the same book in two vocabularies (a scan-adopted
           legacy library), not that the folder is empty. Answering 0 there
           had the Library read "0 chapters" over a full novel and
           auto-download re-fetch all of it. */
        int(
            "SELECT CASE WHEN (" + LISTED_COUNT_SQL + ") > 0 " +
                "THEN (" + LISTED_COUNT_SQL + ") " +
                "ELSE (SELECT COUNT(*) FROM chlist WHERE folder=? AND slug=? AND pos>=0) END",
            folder, slug, folder, slug, folder, slug,
        )

    fun getChapterList(folder: String, slug: String): CachedChapterList? {
        val ordered = ArrayList<String>()
        val source = HashMap<String, String>()
        val translated = HashMap<String, String>()
        var stamp: Folder.Stamp? = null
        var any = false
        readableDatabase.query(
            "chlist", arrayOf("pos", "name", "src", "tr"),
            "folder=? AND slug=?", arrayOf(folder, slug), null, null, "pos",
        ).use { c ->
            while (c.moveToNext()) {
                any = true
                if (c.getInt(0) < 0) {
                    /* the folder stamp, or a meta row from an older build,
                       which decodes to nothing and so reads as no stamp */
                    stamp = Folder.decodeStamp(c.getString(2) ?: "", c.getString(3) ?: "")
                    continue
                }
                val name = c.getString(1)
                ordered.add(name)
                c.getString(2).ifEmpty { null }?.let { source[name] = it }
                c.getString(3).ifEmpty { null }?.let { translated[name] = it }
            }
        }
        if (!any || ordered.isEmpty()) return null
        return CachedChapterList(ordered, source, translated, stamp)
    }

    /* Every change to a listing but a saved chapter also starts LiveSaves
       over: an open chapter list folds saved names into the listing it
       holds, and only add's change is one a name can describe. */
    private fun bumpChlistEpoch(folder: String, slug: String, saved: Boolean = false) {
        chlistEpochs.merge(epochKey(folder, slug), 1L, Long::plus)   // up to 50 savers at once
        if (!saved) LiveSaves.reset(folder, slug)
    }

    fun clearChapterList(folder: String, slug: String) {
        /* Bump FIRST. Bumping after the delete left a window the width of a
           database round-trip in which a walk could finish, read the old
           epoch, pass the check and restore exactly what the delete removed. */
        bumpChlistEpoch(folder, slug)
        dropChapterList(writableDatabase, folder, slug)
    }

    /* clearChapterList's statements, without the epoch bump, so add can run
       them inside its own transaction after bumping first itself. */
    private fun dropChapterList(db: SQLiteDatabase, folder: String, slug: String) {
        db.delete("chlist", "folder=? AND slug=?", arrayOf(folder, slug))
        db.execSQL(FORGET_DISK_BYTES_SQL, arrayOf(folder, slug))
    }

    /* the compress pass rewrites refs across the whole library */
    fun clearAllChapterLists(folder: String) {
        /* One library-wide counter, added to every novel's. Bumping only the
           keys already in the map missed every novel no walk had touched yet
           in this process — including one being walked right now under an
           implicit 0 — so the compress pass could finish mid-walk and the
           stale listing, full of pre-gzip document ids, was written back.

           Bumped FIRST, for the reason clearChapterList states and this one
           had inverted: after the delete there is a window the width of a
           database round-trip in which a walk finishes, reads the old epoch,
           passes the check and writes back exactly what was just deleted —
           and here that is the whole library's worth of stale document ids,
           which is the one thing this call exists to get rid of. */
        chlistEpochAll.incrementAndGet()
        LiveSaves.resetAll()
        writableDatabase.delete("chlist", "folder=?", arrayOf(folder))
    }

    /* Every directory in the tree this library actually owns.
       `dir_name` is where each novel writes; `folder_owner` additionally holds
       names claimed by novels whose rows have since been merged away. The
       compress pass walks the tree the user picked, which can be a shared
       folder they keep other things in, and needs to stay inside these. */
    fun ownedDirNames(folder: String): Set<String> {
        val out = HashSet<String>()
        rows("folder_owner", arrayOf("name"), "folder=?", arrayOf(folder)) { it.getString(0) }
            .filterNotTo(out) { it.isNullOrEmpty() }
        /* Per NOVEL, recorded or guessed, not "the owners, or else the
           guesses": a novel from before directories were recorded has neither
           a directory nor an owner row, and once any other novel had one it
           dropped out of the compress pass for good. */
        diskCaches(folder).mapTo(out) { it.dirName }
        return out
    }

    fun getChapterOrder(folder: String, slug: String): Map<String, Int> =
        rows("chapter_order", arrayOf("filename", "ord"), NOVEL, arrayOf(folder, slug)) {
            it.getString(0) to it.getInt(1)
        }.toMap()

    fun chapterOrderCount(folder: String, slug: String): Int =
        int("SELECT COUNT(*) FROM chapter_order WHERE $NOVEL", folder, slug)

    /* stamp a novel as just-started reading aloud */
    fun setLastRead(folder: String, slug: String, now: Long) =
        updateNovel(folder, slug, "last_read=?", now)

    /* stamp a novel as just-downloaded (equal-star ties sort newest first) */
    fun touchNovel(folder: String, slug: String, now: Long) =
        updateNovel(folder, slug, "last_dl=?", now)

    /* ---- one-time root-folder scan marker ---- */

    fun isScanned(folder: String): Boolean = text("scanned", "at", "folder=?", folder) != null

    fun markScanned(folder: String, now: Long) =
        exec("INSERT OR REPLACE INTO scanned(folder,at) VALUES(?,?)", folder, now)

    fun setDiskCount(folder: String, slug: String, n: Int) =
        updateNovel(folder, slug, "disk_count=?", n)

    /* ---- per-novel on-disk size (Settings "Used") ----

       Forgotten, not updated, when files change: the new size is a
       measurement of the folder, and the folder is not here. Settings
       remeasures only the novels whose size is gone or whose stamp no
       longer matches.

       A provider that reports no mtime compares 0 against 0, so stamp
       alone never notices an app write. Every path that changes bytes
       has to forget:

         - clearChapterList: store.add / removeChapter / renameChapter /
           clear / clearUris, and every other caller that drops the
           listing because files moved (download, delete, rename,
           re-download, translation handover).
         - writeTranslated: translation does not touch chlist.
         - CompressService: each directory it actually rewrote, matched
           by recorded dir_name, folder_owner, or the name Settings
           would resolve — a novel that upgraded with an empty dir_name
           still forgets. Novels already matching the setting stay.
         - DownloadEngine's post-download compressDir: leftover loose
           files after a download, not the library-wide pass.
         - the half-written .part sweep in dedupeExtras: those files
           count toward Used, and extras may be empty so removeChapter
           never runs.

       Must not forget: setChapterOrder (listing identity, not bytes);
       clearAllChapterLists (listings, not sizes — compress forgets
       per rewritten directory); linkUrl / setFingerprint / touchNovel /
       setLastRead. */

    class DiskCache(
        val slug: String,
        val dirName: String,
        val bytes: Long,
        val stamp: Folder.Stamp?,
    )

    /* `dirName` by the same chain as dirNameOrGuess, in one query for the
       whole library. */
    fun diskCaches(folder: String): List<DiskCache> =
        readableDatabase.rawQuery(
            "SELECT n.slug, n.title, n.dir_name, t.english, " +
                "n.disk_bytes, n.disk_stamp_dir, n.disk_stamp_tr " +
                "FROM novels n LEFT JOIN titles t ON t.folder=n.folder AND t.slug=n.slug " +
                "WHERE n.folder=?",
            arrayOf(folder),
        ).use { c ->
            val out = ArrayList<DiskCache>()
            while (c.moveToNext()) {
                val slug = c.getString(0)
                out.add(
                    DiskCache(
                        slug,
                        Ownership.recordedDir(c.getString(2), c.getString(3), c.getString(1) ?: "", slug),
                        if (c.isNull(4)) -1L else c.getLong(4),
                        Folder.decodeStamp(c.getString(5) ?: "", c.getString(6) ?: ""),
                    ),
                )
            }
            out
        }

    fun setDiskBytes(folder: String, slug: String, bytes: Long, stamp: Folder.Stamp) {
        val (dir, tr) = Folder.encodeStamp(stamp)
        updateNovel(folder, slug, "disk_bytes=?, disk_stamp_dir=?, disk_stamp_tr=?", bytes, dir, tr)
    }

    fun forgetDiskBytes(folder: String, slug: String) = exec(FORGET_DISK_BYTES_SQL, folder, slug)

    /* By the name each novel's folder goes by, and by the owner on record:
       either may be the only link from a rewritten folder to its novel. */
    fun forgetDiskBytesForDir(folder: String, dirName: String) {
        val slugs = diskCaches(folder).filter { it.dirName == dirName }.mapTo(HashSet()) { it.slug }
        slugOwningName(folder, dirName)?.let { slugs.add(it) }
        for (slug in slugs) forgetDiskBytes(folder, slug)
    }

    /* ---- novels registry (List Novels screen) ---- */

    /* record a novel the first time it downloads; url/title refresh each run
       but the original started timestamp is kept */
    fun registerNovel(folder: String, slug: String, url: String, title: String, now: Long) {
        insertNovelIfMissing(folder, slug, url, title, now)
        updateNovel(folder, slug, "url=?, title=?", url, title)
    }

    /* Record which URL answered for a novel, WITHOUT touching its title.
       registerNovel rewrites both, and the status sweep passed it the title it
       happened to be displaying — which for a folder-scanned novel is the
       directory name, and which comes back stripped of its "- Author" suffix
       once an author is known. The stored title then stopped matching the
       folder on disk, and every screen that rebuilds a folder name from the
       title lost the novel. */
    fun recordNovelUrl(folder: String, slug: String, url: String, titleIfNew: String, now: Long) {
        insertNovelIfMissing(folder, slug, url, titleIfNew, now)
        updateNovel(folder, slug, "url=?", url)
    }

    private val novelColumns = arrayOf(
        "slug", "url", "title", "started", "total", "complete", "author", "disk_count",
        "last_dl", "last_read", "auto_dl", "translate",
        "resume_page", "resume_url", "resume_before",
        "alt_names", "genres", "source", "description", "status_label",
        "tts_lang", "marked_complete", "site_rating",
    )

    /* One `novels` row read with novelColumns, in that order. */
    private fun readNovel(c: Cursor): NovelRec {
        val page = c.getInt(12)
        return NovelRec(
            c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "",
            c.getString(6) ?: "",
            c.getLong(3), c.getInt(4), c.getInt(5) != 0, c.getInt(7), c.getLong(8),
            c.getLong(9),
            autoDownload = c.getInt(10) != 0,
            /* -1 is "follow the app-wide switch", which is not the
               same as off — see Schema */
            translate = c.getInt(11).let { if (it < 0) null else it != 0 },
            resume = if (page > 0) {
                Resume.Point(page, c.getString(13) ?: "", c.getInt(14))
            } else {
                null
            },
            altNames = c.getString(15) ?: "",
            genres = c.getString(16) ?: "",
            source = c.getString(17) ?: "",
            description = c.getString(18) ?: "",
            statusLabel = c.getString(19) ?: "",
            ttsLang = Voices.pin(c.getString(20)),
            markedComplete = c.getInt(21) != 0,
            siteRating = c.getDouble(22),
        )
    }

    fun novels(folder: String): List<NovelRec> =
        rows("novels", novelColumns, "folder=?", arrayOf(folder)) { readNovel(it) }

    /* One novel's row, for the screens that hold a slug rather than a list.

       Matched exactly first, then by normKey. Slugs drift in punctuation —
       the folder scan derives "library-of-heaven-s-path" from a directory
       name where the site says "library-of-heavens-path" — and this lookup
       decides real money: translateFor reads the per-novel translate
       override through it, so a string-equal miss silently reverted a novel
       the user marked "never translate" to the app-wide switch. Ownership
       and the Library's duplicate merge already compare slugs this way; a
       lookup that doesn't is one of the two halves drifting. */
    /* The exact match is one indexed row — (folder, slug) is the primary
       key — so the reader open, download start and status save that call
       this read one row, not every novel's description; only a miss pays
       for the full scan the normKey match needs. */
    fun novel(folder: String, slug: String): NovelRec? =
        rows("novels", novelColumns, NOVEL, arrayOf(folder, slug)) { readNovel(it) }.firstOrNull()
            ?: novels(folder).firstOrNull { Ownership.normKey(it.slug) == Ownership.normKey(slug) }

    /* ---- per-novel settings ---- */

    fun setAutoDownload(folder: String, slug: String, on: Boolean) =
        updateNovel(folder, slug, "auto_dl=?", if (on) 1 else 0)

    /* null puts the novel back on the app-wide switch */
    fun setTranslate(folder: String, slug: String, on: Boolean?) =
        updateNovel(folder, slug, "translate=?", if (on == null) -1 else if (on) 1 else 0)

    /* Should this novel be translated, given what the app-wide switch says?

       Asked by the download service, which is handed the switch's value by
       whichever screen started the download and has no idea whether this
       particular novel overrides it. */
    fun translateFor(folder: String, slug: String, appWide: Boolean): Boolean =
        try { novel(folder, slug)?.translate } catch (e: Exception) { null } ?: appWide

    /* The user's own "complete". Inserts the row if the novel is only known
       from its chapter index — an UPDATE alone would silently drop the mark.
       Clearing it hands the answer back to the site. */
    fun setMarkedComplete(folder: String, slug: String, title: String, on: Boolean) {
        insertNovelIfMissing(folder, slug, "", title, 0L)
        updateNovel(folder, slug, "marked_complete=?", if (on) 1 else 0)
    }

    /* null / empty puts the novel back on chapter-text detection */
    fun setTtsLang(folder: String, slug: String, lang: String?) =
        updateNovel(folder, slug, "tts_lang=?", Voices.pin(lang).orEmpty())

    /* ---- listing resume point (see Resume) ---- */

    fun setResumePoint(folder: String, slug: String, point: Resume.Point?) =
        updateNovel(
            folder, slug, "resume_page=?, resume_url=?, resume_before=?",
            point?.page ?: 0, point?.url.orEmpty(), point?.before ?: 0,
        )

    fun removeNovel(folder: String, slug: String) =
        writableDatabase.transaction {
            for (table in PICTURE_TABLES + "novels") delete(table, NOVEL, arrayOf(folder, slug))
        }

    /* ---- Slack chapter images (request threads + file→image link) ---- */

    fun rememberImageReq(
        folder: String,
        slug: String,
        chapter: String,
        hash: String,
        threadTs: String,
        startedAt: Long,
    ) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO chapter_image_req(" +
                "folder,slug,chapter,hash,thread_ts,started_at) VALUES(?,?,?,?,?,?)",
            arrayOf(folder, slug, chapter, hash, threadTs, startedAt),
        )
        if (threadTs.isNotEmpty()) setChapterSlack(folder, slug, chapter, threadTs)
    }

    fun markImageReqLooked(folder: String, slug: String, chapter: String) {
        writableDatabase.execSQL(
            "UPDATE chapter_image_req SET looked=1 WHERE folder=? AND slug=? AND chapter=?",
            arrayOf(folder, slug, chapter),
        )
    }

    fun imageReqs(folder: String, slug: String, chapter: String): List<ChapterImageReq> {
        val out = ArrayList<ChapterImageReq>()
        readableDatabase.query(
            "chapter_image_req",
            arrayOf("hash", "thread_ts", "started_at", "looked"),
            "folder=? AND slug=? AND chapter=?",
            arrayOf(folder, slug, chapter),
            null, null, "started_at ASC",
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChapterImageReq(
                        folder, slug, chapter,
                        c.getString(0) ?: "",
                        c.getString(1) ?: "",
                        c.getLong(2),
                        c.getInt(3) != 0,
                    ),
                )
            }
        }
        return out
    }

    /* Chapters that still have a Slack thread and no saved image. */
    fun waitingImageReqs(): List<ChapterImageReq> {
        val out = ArrayList<ChapterImageReq>()
        readableDatabase.rawQuery(
            "SELECT r.folder, r.slug, r.chapter, r.hash, r.thread_ts, r.started_at, r.looked " +
                "FROM chapter_image_req r LEFT JOIN chapters c " +
                "ON c.folder=r.folder AND c.slug=r.slug AND c.filename=r.chapter " +
                "WHERE (c.image IS NULL OR c.image='') AND r.looked=0",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChapterImageReq(
                        c.getString(0) ?: "",
                        c.getString(1) ?: "",
                        c.getString(2) ?: "",
                        c.getString(3) ?: "",
                        c.getString(4) ?: "",
                        c.getLong(5),
                        c.getInt(6) != 0,
                    ),
                )
            }
        }
        return out
    }

    private fun ensureChapterRow(folder: String, slug: String, chapter: String) {
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO chapters(folder,slug,filename,uri) VALUES(?,?,?,'')",
            arrayOf(folder, slug, chapter),
        )
    }

    fun setChapterSlack(folder: String, slug: String, chapter: String, threadTs: String) {
        if (threadTs.isEmpty()) return
        ensureChapterRow(folder, slug, chapter)
        writableDatabase.execSQL(
            "UPDATE chapters SET slack_thread=? WHERE folder=? AND slug=? AND filename=?",
            arrayOf(threadTs, folder, slug, chapter),
        )
    }

    fun chapterSlack(folder: String, slug: String, chapter: String): String {
        readableDatabase.query(
            "chapters", arrayOf("slack_thread"),
            "folder=? AND slug=? AND filename=?",
            arrayOf(folder, slug, chapter),
            null, null, null,
        ).use { c ->
            if (!c.moveToFirst()) return ""
            return c.getString(0).orEmpty()
        }
    }

    fun clearChapterSlack(folder: String, slug: String, chapter: String) {
        writableDatabase.execSQL(
            "UPDATE chapters SET slack_thread='' WHERE folder=? AND slug=? AND filename=?",
            arrayOf(folder, slug, chapter),
        )
        writableDatabase.delete(
            "chapter_image_req",
            "folder=? AND slug=? AND chapter=?",
            arrayOf(folder, slug, chapter),
        )
    }

    fun setChapterImage(
        folder: String,
        slug: String,
        chapter: String,
        image: String,
        alt: String = "",
    ) {
        /* A blank alt keeps whatever is already stored — keepImage
           rewrites the image path and must not wipe a caption saved from
           Slack. The Slack thread is dropped once the disk path is set:
           the file is the record, and we must not list Slack for it. */
        val kept = alt.trim().ifEmpty { chapterImageAlt(folder, slug, chapter) }
        ensureChapterRow(folder, slug, chapter)
        writableDatabase.execSQL(
            "UPDATE chapters SET image=?, image_alt=?, slack_thread='' " +
                "WHERE folder=? AND slug=? AND filename=?",
            arrayOf(image, kept, folder, slug, chapter),
        )
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO chapter_image(folder,slug,chapter,image,alt) VALUES(?,?,?,?,?)",
            arrayOf(folder, slug, chapter, image, kept),
        )
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO chapter_picture(folder,slug,chapter,ord,image,alt) VALUES(?,?,?,?,?,?)",
            arrayOf(folder, slug, chapter, 0, image, kept),
        )
        writableDatabase.delete(
            "chapter_image_req",
            "folder=? AND slug=? AND chapter=?",
            arrayOf(folder, slug, chapter),
        )
    }

    /* Replace every picture on a chapter, in order. The first is also the
       picture the chapter row points at, so a screen that asks for one
       still gets one. */
    fun setChapterPictures(
        folder: String,
        slug: String,
        chapter: String,
        images: List<Pair<String, String>>,
    ) {
        if (images.isEmpty()) {
            clearChapterImage(folder, slug, chapter)
            return
        }
        ensureChapterRow(folder, slug, chapter)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "chapter_picture",
                "folder=? AND slug=? AND chapter=?",
                arrayOf(folder, slug, chapter),
            )
            images.forEachIndexed { i, (image, alt) ->
                db.execSQL(
                    "INSERT INTO chapter_picture(folder,slug,chapter,ord,image,alt) VALUES(?,?,?,?,?,?)",
                    arrayOf(folder, slug, chapter, i, image, alt.trim()),
                )
            }
            val first = images.first()
            val alt = first.second.trim()
            db.execSQL(
                "UPDATE chapters SET image=?, image_alt=?, slack_thread='' " +
                    "WHERE folder=? AND slug=? AND filename=?",
                arrayOf(first.first, alt, folder, slug, chapter),
            )
            db.execSQL(
                "INSERT OR REPLACE INTO chapter_image(folder,slug,chapter,image,alt) VALUES(?,?,?,?,?)",
                arrayOf(folder, slug, chapter, first.first, alt),
            )
            db.delete(
                "chapter_image_req",
                "folder=? AND slug=? AND chapter=?",
                arrayOf(folder, slug, chapter),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun chapterPictures(folder: String, slug: String, chapter: String): List<ChapterImage> {
        val out = ArrayList<ChapterImage>()
        readableDatabase.query(
            "chapter_picture",
            arrayOf("image", "alt", "ord"),
            "folder=? AND slug=? AND chapter=? AND image<>''",
            arrayOf(folder, slug, chapter),
            null, null, "ord",
        ).use { c ->
            while (c.moveToNext()) {
                val image = c.getString(0).orEmpty()
                if (image.isEmpty()) continue
                out.add(ChapterImage(chapter, image, c.getString(1).orEmpty(), c.getInt(2)))
            }
        }
        if (out.isNotEmpty()) return out
        val one = chapterImage(folder, slug, chapter) ?: return emptyList()
        return listOf(ChapterImage(chapter, one, chapterImageAlt(folder, slug, chapter), 0))
    }

    fun chapterImages(folder: String, slug: String): List<ChapterImage> {
        val out = ArrayList<ChapterImage>()
        val seen = HashSet<String>()
        readableDatabase.query(
            "chapter_picture",
            arrayOf("chapter", "image", "alt", "ord"),
            "folder=? AND slug=? AND image<>''",
            arrayOf(folder, slug),
            null, null, "ord",
        ).use { c ->
            while (c.moveToNext()) {
                val chapter = c.getString(0).orEmpty()
                val image = c.getString(1).orEmpty()
                if (chapter.isEmpty() || image.isEmpty()) continue
                seen.add(chapter)
                out.add(ChapterImage(chapter, image, c.getString(2).orEmpty(), c.getInt(3)))
            }
        }
        readableDatabase.query(
            "chapters",
            arrayOf("filename", "image", "image_alt"),
            "folder=? AND slug=? AND image<>''",
            arrayOf(folder, slug),
            null, null, null,
        ).use { c ->
            while (c.moveToNext()) {
                val chapter = c.getString(0).orEmpty()
                val image = c.getString(1).orEmpty()
                if (chapter.isEmpty() || image.isEmpty() || chapter in seen) continue
                out.add(ChapterImage(chapter, image, c.getString(2).orEmpty(), 0))
            }
        }
        return out
    }

    /* the chapter whose picture is this document, if any */
    fun chapterWithImage(folder: String, slug: String, image: String): String? {
        readableDatabase.query(
            "chapters", arrayOf("filename"),
            "folder=? AND slug=? AND image=?",
            arrayOf(folder, slug, image),
            null, null, null, "1",
        ).use { c -> if (c.moveToFirst()) return c.getString(0) }
        readableDatabase.query(
            "chapter_picture", arrayOf("chapter"),
            "folder=? AND slug=? AND image=?",
            arrayOf(folder, slug, image),
            null, null, null, "1",
        ).use { c -> return if (c.moveToFirst()) c.getString(0) else null }
    }

    fun chapterImage(folder: String, slug: String, chapter: String): String? {
        readableDatabase.query(
            "chapters", arrayOf("image"),
            "folder=? AND slug=? AND filename=? AND image<>''",
            arrayOf(folder, slug, chapter),
            null, null, null,
        ).use { c ->
            if (!c.moveToFirst()) return null
            return c.getString(0)?.takeIf { it.isNotEmpty() }
        }
    }

    fun chapterImageAlt(folder: String, slug: String, chapter: String): String {
        readableDatabase.query(
            "chapters", arrayOf("image_alt"),
            "folder=? AND slug=? AND filename=?",
            arrayOf(folder, slug, chapter),
            null, null, null,
        ).use { c ->
            if (!c.moveToFirst()) return ""
            return c.getString(0).orEmpty()
        }
    }

    /* chapterImage and chapterImageAlt for every chapter of a novel
       that has a picture, in one query: chapter file name to
       (image, alt). */
    fun linkedImagesAndAlts(folder: String, slug: String): Map<String, Pair<String, String>> {
        val out = HashMap<String, Pair<String, String>>()
        readableDatabase.query(
            "chapters", arrayOf("filename", "image", "image_alt"),
            "folder=? AND slug=? AND image<>''",
            arrayOf(folder, slug),
            null, null, null,
        ).use { c ->
            while (c.moveToNext()) {
                val chapter = c.getString(0).orEmpty()
                val image = c.getString(1).orEmpty()
                if (chapter.isEmpty() || image.isEmpty() || chapter in out) continue
                out[chapter] = image to c.getString(2).orEmpty()
            }
        }
        return out
    }

    fun clearChapterImage(folder: String, slug: String, chapter: String) {
        writableDatabase.execSQL(
            "UPDATE chapters SET image='', image_alt='' WHERE folder=? AND slug=? AND filename=?",
            arrayOf(folder, slug, chapter),
        )
        writableDatabase.delete(
            "chapter_image",
            "folder=? AND slug=? AND chapter=?",
            arrayOf(folder, slug, chapter),
        )
        writableDatabase.delete(
            "chapter_picture",
            "folder=? AND slug=? AND chapter=?",
            arrayOf(folder, slug, chapter),
        )
    }

    /* Drop one picture from whichever chapter holds it now. By its file,
       not by chapter: a download can move the row to another name. */
    fun forgetPicture(folder: String, slug: String, image: String) {
        val db = writableDatabase
        val picture = arrayOf(folder, slug, image)
        db.beginTransaction()
        try {
            db.execSQL(
                "UPDATE chapters SET image='', image_alt='' WHERE folder=? AND slug=? AND image=?",
                picture,
            )
            db.delete("chapter_image", "folder=? AND slug=? AND image=?", picture)
            db.delete("chapter_picture", "folder=? AND slug=? AND image=?", picture)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /* Write every novel-page info field we have. Blank inputs leave the stored
       value alone — a status check that failed to find genres must not wipe
       ones a previous download already recorded. A null rating leaves it
       alone too; 0 records that the page was read and prints none. */
    fun setNovelInfo(
        folder: String,
        slug: String,
        author: String? = null,
        altNames: String? = null,
        genres: String? = null,
        source: String? = null,
        description: String? = null,
        statusLabel: String? = null,
        siteRating: Double? = null,
    ) {
        /* One UPDATE for every field that is set, not one per field: this
           runs once per download and per status check. */
        val cols = ArrayList<String>()
        val args = ArrayList<Any>()
        fun put(col: String, v: String?) {
            if (!v.isNullOrBlank()) {
                cols.add("$col=?")
                args.add(v.trim())
            }
        }
        put("author", author)
        put("alt_names", altNames)
        put("genres", genres)
        put("source", source)
        put("description", description)
        put("status_label", statusLabel)
        if (siteRating != null) {
            cols.add("site_rating=?")
            args.add(siteRating.coerceIn(0.0, 10.0))
        }
        if (cols.isEmpty()) return
        updateNovel(folder, slug, cols.joinToString(", "), *args.toTypedArray())
    }

    /* The reader's own words for a book added from the phone. Blank is an
       answer here, unlike in setNovelInfo: it clears the author or the
       description. The folder keeps the name it was given (dir_name). */
    fun setBookDetails(folder: String, slug: String, title: String, author: String, description: String) =
        updateNovel(folder, slug, "title=?, author=?, description=?", title, author, description)

    fun updateNovelCheck(folder: String, slug: String, total: Int, complete: Boolean) {
        /* Read the old total first. A higher one means chapters arrived;
           the first total a novel ever gets does not. */
        val previous = int("SELECT total FROM novels WHERE $NOVEL", folder, slug)
        updateNovel(folder, slug, "total=?, complete=?", total, if (complete) 1 else 0)
        if (LibraryUnread.grew(previous, total)) {
            prefs.edit().putLong(LibraryUnread.ADDED_PREFIX + slug, System.currentTimeMillis()).apply()
        }
    }

    /* distinct novels present in the chapter index but never registered
       (downloaded by an app version before the novels table existed) */
    fun chapterSlugs(folder: String): List<String> =
        readableDatabase.query(
            true, "chapters", arrayOf("slug"), "folder=?", arrayOf(folder), null, null, "slug", null,
        ).use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }

    fun chapterCount(folder: String, slug: String): Int =
        int("SELECT COUNT(*) FROM chapters WHERE $NOVEL", folder, slug)

    /* Does the index know about any OTHER novel in this tree?

       This is what tells a reinstall apart from a collision. Both arrive at
       an existing folder that nothing in the database claims; only one of
       them is somebody else's work. If the index has never heard of any novel
       here, no other novel can be the folder's owner — the app was reinstalled
       (or its data cleared) on top of a library that is still on disk. If it
       does know other novels, an unclaimed folder under our name may well be
       one of theirs, from before names were recorded, and we step aside. */
    fun hasOtherChapters(folder: String, slug: String): Boolean =
        int("SELECT EXISTS(SELECT 1 FROM chapters WHERE folder=? AND slug<>?)", folder, slug) != 0

    /* ---- translated novel-folder name cache: slug -> "English (Vietnamese)" ---- */

    fun getTitle(folder: String, slug: String): String? = text("titles", "english", NOVEL, folder, slug)

    fun setTitle(folder: String, slug: String, english: String) =
        exec("INSERT OR REPLACE INTO titles(folder,slug,english) VALUES(?,?,?)", folder, slug, english)

    /* Which novel already answers to this folder name, if any. Folder names
       come from sanitised titles, and sanitising folds away tone marks — on a
       Vietnamese site two genuinely different novels routinely reduce to the
       same name. Chapters are named by position, so the second novel writes
       Chapter 1..N straight over the first one's.

       Its own table. This started out reusing `titles`, which is the
       TRANSLATED-title cache: claiming a folder there overwrote the English
       name, so a single untranslated run pointed the whole library at an
       empty folder, discarded a paid title translation, and made
       ensureEnglishTitle short-circuit on the Vietnamese name so translation
       could never be turned on afterwards. */
    fun slugOwningName(folder: String, name: String): String? =
        text("folder_owner", "slug", "folder=? AND name=?", folder, name)

    /* The directory this novel actually writes into. Recorded because it
       cannot be re-derived: a novel pushed off a colliding name lives under
       "Title (slug)", and recomputing the name from the title each run gives
       the UNSUFFIXED one — which is another novel's folder. */
    fun dirNameFor(folder: String, slug: String): String? =
        text("novels", "dir_name", NOVEL, folder, slug)?.ifEmpty { null }

    /* The folder to open for a novel, for the screens that hold only a slug
       and a title. They all used to rebuild it from the title, and the title
       is the one thing that cannot answer this:

         - a novel pushed off a colliding name lives under "Title (slug)",
           while the title rebuilds the UNSUFFIXED name — another novel's
           folder, which one screen then RECURSIVELY DELETED;
         - a novel downloaded before translation was switched on keeps its
           VIETNAMESE folder for good, while the English title is cached and
           is what every screen rebuilds the name from — so the rebuilt name
           is a directory that does not exist. This used to be the rare case
           of a rename the provider refused; since the rename was removed
           (Ownership.translatedFolder) it is the ordinary state of every
           novel translated after it was first downloaded;
         - the status sweep rewrites `novels.title`, and once an author is
           known it is stored stripped — so the name stops matching the folder
           on disk with no collision involved at all.

       The recorded directory is the answer to all three. The rest is only a
       fallback for a library older than the column. */
    fun dirNameOrGuess(folder: String, slug: String, title: String): String =
        Ownership.recordedDir(dirNameFor(folder, slug), getTitle(folder, slug), title, slug)

    /* Resume a Slack image wait. dir_name is empty on libraries that
       upgraded before it was seeded — looking only there skipped every
       waiting chapter (Logs: "resume skip no folder"). Fall back to the
       title, then any novels row with this slug. */
    fun imageResumeDir(folder: String, slug: String): Pair<String, String>? {
        if (slug.isEmpty()) return null
        fun resolve(f: String): Pair<String, String>? {
            if (f.isEmpty()) return null
            val rec = try { novel(f, slug) } catch (e: Exception) { null }
            val dir = dirNameOrGuess(f, slug, rec?.title ?: "")
            return if (dir.isNotEmpty()) f to dir else null
        }
        resolve(folder)?.let { return it }
        readableDatabase.rawQuery(
            "SELECT folder FROM novels WHERE slug=? LIMIT 1",
            arrayOf(slug),
        ).use { c ->
            if (c.moveToFirst()) {
                val f = c.getString(0).orEmpty()
                if (f.isNotEmpty() && f != folder) resolve(f)?.let { return it }
            }
        }
        return null
    }

    fun setDirName(folder: String, slug: String, name: String) =
        updateNovel(folder, slug, "dir_name=?", name)

    fun claimFolderName(folder: String, name: String, slug: String) =
        exec("INSERT OR REPLACE INTO folder_owner(folder,name,slug) VALUES(?,?,?)", folder, name, slug)

    /* Claim a name only if nobody already holds it.

       The folder scan adopts directories it finds on disk and invents a slug
       from the directory name, so it must not be able to take a name from the
       novel that really owns it — that pushed the real one into a fresh folder
       and re-downloaded it. But it must still record that the folder is SPOKEN
       FOR: without any claim, `Ownership.ours` sees no owner, no recorded
       directory and no chapters in the index (the scan writes none) and hands
       the folder to the next novel whose title sanitises to the same name,
       which then adopts the other book's chapters as its own. */
    fun claimFolderNameIfFree(folder: String, name: String, slug: String) =
        exec("INSERT OR IGNORE INTO folder_owner(folder,name,slug) VALUES(?,?,?)", folder, name, slug)

    /* The novel is gone and its folder with it — let go of the name, or it
       stays reserved for a slug that no longer exists and the next novel that
       sanitises to it is pushed into a "Title (slug)" folder for nothing. */
    fun releaseFolderName(folder: String, slug: String) {
        writableDatabase.delete("folder_owner", "folder=? AND slug=?", arrayOf(folder, slug))
    }

    /* ---- pending Message Batches (orphaned-batch recovery) ---- */

    /* `files` is where each chapter lived when the batch was submitted, and a
       filename is a position, not an identity — the listing shifts and the
       renamer moves every file. `urls` records the page each one came from so
       a batch collected days later can be re-pointed at wherever those
       chapters live now. Rows written before this column carry no urls and
       fall back to the filenames, which is what they always did. */
    fun addPending(
        folder: String,
        slug: String,
        batchId: String,
        files: List<String>,
        urls: List<String>,
        created: Long,
        wantTitle: String? = null,
    ) {
        exec(
            "INSERT OR REPLACE INTO pending_batches(batch_id,folder,slug,files,urls,created,tries,want_title) VALUES(?,?,?,?,?,?,0,?)",
            batchId, folder, slug, JSONArray(files).toString(), JSONArray(urls).toString(), created, wantTitle,
        )
    }

    /* pending batches for one novel whose results Anthropic still retains */
    fun pendingFor(folder: String, slug: String, now: Long): List<PendingBatch> =
        rows(
            "pending_batches", arrayOf("batch_id", "files", "created", "tries", "want_title", "urls"),
            NOVEL, arrayOf(folder, slug), "created",
        ) { c ->
            PendingBatch(
                c.getString(0), jsonList(c.getString(1)), c.getLong(2),
                c.getInt(3), c.getString(4), jsonList(c.getString(5)),
            )
        }.filter { now - it.created < RETAIN_MS }

    private fun jsonList(s: String?): List<String> {
        val out = ArrayList<String>()
        if (s.isNullOrEmpty()) return out
        try {
            val arr = JSONArray(s)
            for (i in 0 until arr.length()) out.add(arr.getString(i))
        } catch (e: Exception) {}
        return out
    }

    fun removePending(batchId: String) {
        writableDatabase.delete("pending_batches", "batch_id=?", arrayOf(batchId))
    }

    /* record a failed recovery attempt; returns the new try count */
    fun bumpPendingTries(batchId: String): Int {
        exec("UPDATE pending_batches SET tries=tries+1 WHERE batch_id=?", batchId)
        return int("SELECT tries FROM pending_batches WHERE batch_id=?", batchId)
    }

    /* startup hygiene: drop records whose results are no longer retained */
    fun prunePending(now: Long) {
        writableDatabase.delete(
            "pending_batches", "created < ?", arrayOf((now - RETAIN_MS).toString()),
        )
    }

    /* translation glossary: Vietnamese term -> fixed English rendering */
    fun getNames(folder: String, slug: String): LinkedHashMap<String, String> =
        rows("names", arrayOf("vi", "en"), NOVEL, arrayOf(folder, slug), "vi") {
            it.getString(0) to it.getString(1)
        }.toMap(LinkedHashMap())

    fun addNames(folder: String, slug: String, pairs: List<Pair<String, String>>) =
        writableDatabase.transaction {
            for ((vi, en) in pairs) {
                execSQL(
                    "INSERT OR IGNORE INTO names(folder,slug,vi,en) VALUES(?,?,?,?)",
                    arrayOf(folder, slug, vi, en),
                )
            }
        }

    /* filename -> document URI for one novel, ordered by filename */
    fun get(folder: String, slug: String): LinkedHashMap<String, String> =
        rows("chapters", arrayOf("filename", "uri"), NOVEL, arrayOf(folder, slug), "filename") {
            it.getString(0) to it.getString(1)
        }.toMap(LinkedHashMap())

    /* page URL -> the filename that chapter lives under. This is the novel's
       identity map: a chapter keeps its file for life, so the site is free to
       relabel or renumber it without us downloading it again under a new
       name. Rows written before the url column existed are skipped. */
    fun urlMap(folder: String, slug: String): HashMap<String, String> =
        chapterUrls(folder, slug).associateTo(HashMap()) { (file, url) -> url to file }

    private fun chapterUrls(folder: String, slug: String): List<Pair<String, String>> =
        rows(
            "chapters", arrayOf("filename", "url"),
            "$NOVEL AND url IS NOT NULL AND url<>''", arrayOf(folder, slug),
        ) { it.getString(0) to it.getString(1) }

    /* a chapter's file moved to a new name (the listing shifted under it) */
    fun renameChapter(folder: String, slug: String, from: String, to: String, uri: String) {
        writableDatabase.transaction {
            /* Called once per on-disk form — the plain file and its .gz — with
               the SAME base names both times. Without this guard the second
               call deletes the row the first one just migrated, taking the
               url identity with it: exactly the loss the index is meant to
               prevent, through a different door. */
            val hasFrom = rawQuery(
                "SELECT 1 FROM chapters WHERE folder=? AND slug=? AND filename=? LIMIT 1",
                arrayOf(folder, slug, from),
            ).use { it.moveToFirst() }
            if (hasFrom) {
                delete("chapters", "$NOVEL AND filename=?", arrayOf(folder, slug, to))
                execSQL(
                    "UPDATE chapters SET filename=?, uri=? WHERE folder=? AND slug=? AND filename=?",
                    arrayOf(to, uri, folder, slug, from),
                )
                /* Pictures and picture requests are keyed by filename too.
                   Left behind, the background poll saved this chapter's
                   picture onto whichever chapter moved into the old name. */
                for (table in PICTURE_TABLES) {
                    delete(table, "$NOVEL AND chapter=?", arrayOf(folder, slug, to))
                    execSQL(
                        "UPDATE $table SET chapter=? WHERE folder=? AND slug=? AND chapter=?",
                        arrayOf(to, folder, slug, from),
                    )
                }
            } else {
                /* already migrated — just refresh where it lives */
                execSQL(
                    "UPDATE chapters SET uri=? WHERE folder=? AND slug=? AND filename=?",
                    arrayOf(uri, folder, slug, to),
                )
            }
        }
        /* the resolved listing caches names AND document ids; every other
           mutator drops it, this one didn't — leaving the reader dead ids for
           every chapter that moved */
        clearChapterList(folder, slug)
    }

    /* filename -> (size, content hash) for everything we've fingerprinted.
       Hashing costs a read, so it's only ever done for files we suspect of
       being duplicates, and remembered here so a later pass never repeats
       it. */
    fun fingerprints(folder: String, slug: String): HashMap<String, Pair<Long, String>> =
        rows(
            "chapters", arrayOf("filename", "size", "hash"),
            "$NOVEL AND hash<>''", arrayOf(folder, slug),
        ) { it.getString(0) to Pair(it.getLong(1), it.getString(2)) }.toMap(HashMap())

    fun setFingerprint(folder: String, slug: String, filename: String, size: Long, hash: String) {
        /* The files this is called for are precisely the ones with no row —
           dedupe hashes leftovers nothing has indexed. UPDATE alone matched
           nothing, so the hash was thrown away and every later sweep re-read
           and re-hashed the same files forever. Insert the row first. */
        ensureChapterRow(folder, slug, filename)
        exec(
            "UPDATE chapters SET size=?, hash=? WHERE folder=? AND slug=? AND filename=?",
            size, hash, folder, slug, filename,
        )
    }

    fun removeChapter(folder: String, slug: String, filename: String) {
        val gone = writableDatabase.transaction {
            /* Its pictures too: the next chapter to be saved under this name
               would otherwise show them as its own. */
            for (table in PICTURE_TABLES) {
                delete(table, "$NOVEL AND chapter=?", arrayOf(folder, slug, filename))
            }
            delete("chapters", "$NOVEL AND filename=?", arrayOf(folder, slug, filename))
        }
        /* One fewer file on disk. Without this the Library kept counting it:
           clearChapterList drops the resolved listing, so the row falls back
           to disk_count, which a delete never lowered.

           Only when a row actually went. A chapter present as both
           "Chapter 900.txt" and "Chapter 900.txt.gz" — what an interrupted
           compress pass leaves — is two files sharing one base name, so the
           dedupe calls this twice and the count would fall by two for one
           chapter. That undercount is the same bug as the 103/100 overcount,
           just pointing the other way. */
        if (gone > 0) {
            exec(
                "UPDATE novels SET disk_count=disk_count-1 WHERE folder=? AND slug=? AND disk_count>0",
                folder, slug,
            )
        }
        clearChapterList(folder, slug)
    }

    /* adopt a file downloaded before URLs were recorded */
    fun linkUrl(folder: String, slug: String, filename: String, url: String) =
        exec("UPDATE chapters SET url=? WHERE folder=? AND slug=? AND filename=?", url, folder, slug, filename)

    fun add(folder: String, slug: String, filename: String, uri: String, url: String = "") {
        /* INSERT OR REPLACE would drop the row and wipe the picture path
           and Slack thread. Insert only what's missing, then update the
           location — the same shape as addAll. */
        /* The listing changed. Bump FIRST and outside the transaction, for
           the reason clearChapterList states: the epoch has to move before
           the cached listing is deleted. The four writes then commit once —
           this runs per saved chapter from up to 50 coroutines, and four
           autocommits each made a 2,000-chapter download 8,000 commits. */
        bumpChlistEpoch(folder, slug, saved = true)
        writableDatabase.transaction {
            execSQL(
                "INSERT OR IGNORE INTO chapters(folder,slug,filename,uri,url) VALUES(?,?,?,?,?)",
                arrayOf(folder, slug, filename, uri, url),
            )
            execSQL(
                "UPDATE chapters SET uri=?, url=CASE WHEN ?='' THEN url ELSE ? END " +
                    "WHERE folder=? AND slug=? AND filename=?",
                arrayOf(uri, url, url, folder, slug, filename),
            )
            dropChapterList(this, folder, slug)
        }
        /* After the commit, never before: an open chapter list shows this
           name straight away, and a row that failed to commit must not be. */
        LiveSaves.added(folder, slug, filename)
    }

    fun addAll(folder: String, slug: String, items: List<Pair<String, String>>) {
        writableDatabase.transaction {
            for ((name, uri) in items) {
                /* INSERT OR REPLACE would drop the row and write a fresh one,
                   defaulting url/size/hash away — and url is this file's
                   identity, which nothing on disk can reconstruct. Insert
                   only what's missing, then update the location alone. */
                execSQL(
                    "INSERT OR IGNORE INTO chapters(folder,slug,filename,uri) VALUES(?,?,?,?)",
                    arrayOf(folder, slug, name, uri),
                )
                execSQL(
                    "UPDATE chapters SET uri=? WHERE folder=? AND slug=? AND filename=?",
                    arrayOf(uri, folder, slug, name),
                )
            }
            dropChapterList(this, folder, slug)   // listing changed
            bumpChlistEpoch(folder, slug)   // same reason as setChapterOrder
        }
    }

    /* filename -> the page it came from, for every file we can identify.
       This is the map that makes a stray file answerable: is it a chapter
       the site still lists, one it dropped, or something we've never seen? */
    fun fileUrls(folder: String, slug: String): HashMap<String, String> =
        chapterUrls(folder, slug).toMap(HashMap())

    /* The folder moved, so every cached URI is stale — but WHICH chapter each
       file is hasn't changed. Drop the location, keep the identity; clear()
       would throw both away and leave the novel unidentifiable. */
    fun clearUris(folder: String, slug: String) {
        exec("UPDATE chapters SET uri='' WHERE folder=? AND slug=?", folder, slug)
        clearChapterList(folder, slug)
    }

    fun clear(folder: String, slug: String) {
        writableDatabase.transaction {
            for (table in PICTURE_TABLES + "chapters") delete(table, NOVEL, arrayOf(folder, slug))
        }
        clearChapterList(folder, slug)
    }
}
