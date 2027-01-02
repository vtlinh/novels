package dev.vtlinh.noveldownloader

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.DocumentsContract
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/* Everything the app knows about a library, kept in the library folder beside
   the novels: {root}/novel-library holds the settings and reading places
   (SavedSettings), the records (SavedLibrary) and the covers. Copy the folder
   to another phone, or install the app again, and picking it brings all of it
   back.

   THE RULE: nothing is written to a folder before what it already holds has
   been read. A folder is "opened" once that is done (OPENED_KEY), and save
   refuses any other. A file another install wrote is read too, even at an
   address this one has used all along: it came in with a copied folder.

   Every file is replaced by writing the new one whole beside it first, so a
   phone that dies in the middle leaves a good one. */
object LibraryFile {

    const val DIR = "novel-library"
    private const val COVERS = "covers"

    internal const val OWNER_KEY = "libraryFileOwner"
    internal const val OPENED_KEY = "libraryFileOpened"
    internal const val HASH_KEY = "libraryFileHash"
    internal const val SIZE_KEY = "libraryFileSize"
    internal const val TAKEN_KEY = "libraryFileTaken"

    private enum class Kept(val file: String, val fresh: String, val mime: String) {
        SETTINGS("settings.json", "settings.new.json", "application/json"),
        RECORDS("library.db.gz", "library.new.db.gz", "application/gzip"),
    }

    sealed interface Opened {
        /* nothing was saved there, or nothing this phone does not have */
        object Ready : Opened
        class Restored(val novels: Int) : Opened
        /* not whole: still being copied, or broken */
        object Damaged : Opened
        object TooNew : Opened
        /* a download is writing the records this would replace */
        object Busy : Opened
        class Failed(val why: String?) : Opened
    }

    /* How many times a saved library was read in since the app started. A
       screen that shows settings holds the old ones once this has moved. */
    val restores: StateFlow<Int> get() = restoresFlow
    private val restoresFlow = MutableStateFlow(0)

    /* What the Library should say about a saved library it can't use. */
    @Volatile var notice: String? = null
        private set

    private class NotWhole(cause: Throwable? = null) : Exception(cause)

    /* ---- reading ---- */

    /* Take the folder the user just picked as the download folder. It only
       becomes that once its saved library is in, so nothing looks through the
       folder, or writes to it, before. `startOver` sets a saved library that
       can't be read aside. */
    @Synchronized
    fun adopt(ctx: Context, uri: Uri, startOver: Boolean = false): Opened {
        if (DownloadService.isBusy()) return Opened.Busy
        /* so that coming back to the folder in use now finds it up to date */
        save(ctx)
        val found = try {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            if (startOver) Shelf.find(ctx, uri)?.setAside()
            open(ctx, uri.toString())
        } catch (e: Exception) {
            Opened.Failed(e.message)
        }
        if (found is Opened.Ready || found is Opened.Restored) notice = null
        return found
    }

    /* Look at the folder in use, for one that is new to this version of the
       app and for one that was copied over it. True when a saved library was
       read in, and every screen still open shows what was there before. */
    @Synchronized
    fun sync(ctx: Context): Boolean {
        val folder = ctx.appPrefs.libraryFolder ?: return false
        if (DownloadService.isBusy() || !Saf.hasGrant(ctx.contentResolver, folder)) return false
        val found = open(ctx, folder)
        notice = when (found) {
            is Opened.Damaged -> "The library saved in this folder can't be read. Pick the folder again in Settings."
            is Opened.TooNew -> TOO_NEW
            else -> null
        }
        if (found is Opened.Restored) log("read the library saved in the folder, ${found.novels} novel(s)")
        if (found is Opened.Failed) log("could not look at the library saved in the folder (${found.why})")
        return found is Opened.Restored
    }

    const val TOO_NEW = "This folder was last used by a newer version of the app. Update the app, then pick the folder again."

    internal enum class Step { NOTHING_SAVED, UP_TO_DATE, NOT_WHOLE, TAKEN, READ }

    /* What to do about the files found in a folder. `ours` is whether this
       install wrote the settings, null when there are none; `taken` whether
       exactly these files were read in before, and only putting our name on
       them failed. */
    internal fun step(ours: Boolean?, records: Boolean, opened: Boolean, taken: Boolean): Step = when {
        ours == null && !records -> Step.NOTHING_SAVED
        ours == true && opened -> Step.UP_TO_DATE
        /* the two are always written together, so the rest is still coming */
        ours == false && !records -> Step.NOT_WHOLE
        taken -> Step.TAKEN
        else -> Step.READ
    }

    private fun open(ctx: Context, folder: String): Opened = try {
        DownloadStore.of(ctx).writableDatabase   // a new one closes the folder, see DownloadStore.onCreate
        val prefs = ctx.appPrefs
        val shelf = Shelf.find(ctx, Uri.parse(folder))
        val text = shelf?.text(Kept.SETTINGS)
        val settings = text?.let {
            try { SavedSettings.parse(it) } catch (e: org.json.JSONException) { throw NotWhole(e) }
        }
        val records = shelf?.entry(Kept.RECORDS)
        val ours = settings?.let { it.owner == owner(ctx) }
        val these = "$folder ${Scenes.contentHash(text.orEmpty())} ${records?.size}"
        val step = step(
            ours, records != null,
            opened = prefs.getString(OPENED_KEY, null) == folder,
            taken = prefs.getString(TAKEN_KEY, null) == these,
        )
        when {
            step == Step.NOTHING_SAVED || shelf == null -> opened(ctx, folder, null)
            step == Step.UP_TO_DATE -> Opened.Ready
            step == Step.NOT_WHOLE -> Opened.Damaged
            else -> {
                if (step == Step.READ) {
                    if (records != null) readRecords(ctx, shelf, records, folder)
                    readCovers(ctx, shelf)
                    /* our own settings, in a folder that was moved: the ones
                       here are at least as new */
                    if (settings != null && ours == false) storeSettings(ctx, settings)
                    prefs.edit().putString(TAKEN_KEY, these).commitOrThrow()
                }
                /* Ours from here on, before the folder counts as opened: left
                   with the other owner's name, it would be read in again over
                   whatever changed since. */
                shelf.sweep()
                shelf.replace(Kept.SETTINGS) { it.write(current(ctx).toJson().toByteArray()) }
                opened(ctx, folder, records)
                restoresFlow.value++
                Opened.Restored(DownloadStore.of(ctx).novels(folder).size)
            }
        }
    } catch (e: SavedSettings.TooNew) {
        Opened.TooNew
    } catch (e: NotWhole) {
        Opened.Damaged
    } catch (e: Exception) {
        Opened.Failed(e.message)
    }

    /* Last: cut short before this, the folder is simply opened again. */
    private fun opened(ctx: Context, folder: String, records: Saf.Entry?): Opened {
        ctx.appPrefs.edit().putString(TREE_KEY, folder).putString(OPENED_KEY, folder)
            .putString(SIZE_KEY, records?.size?.toString()).remove(HASH_KEY).remove(TAKEN_KEY).commitOrThrow()
        return Opened.Ready
    }

    private fun files(ctx: Context) =
        mapOf(SavedSettings.APP to ctx.appPrefs, SavedSettings.SPEECH to SpeechEdits.prefs(ctx))

    private fun storeSettings(ctx: Context, settings: SavedSettings) {
        for ((name, prefs) in files(ctx)) {
            val saved = settings.prefs[name] ?: continue
            prefs.edit().putAll(SavedSettings.toStore(name, prefs.all, saved)).commitOrThrow()
        }
    }

    private fun current(ctx: Context) =
        SavedSettings(owner(ctx), files(ctx).mapValues { SavedSettings.kept(it.value.all) })

    private fun SharedPreferences.Editor.commitOrThrow() {
        if (!commit()) throw IOException("the phone could not store the settings")
    }

    private fun SharedPreferences.Editor.putAll(values: Map<String, Any>): SharedPreferences.Editor = apply {
        for ((key, v) in values) when (v) {
            is String -> putString(key, v)
            is Int -> putInt(key, v)
            is Long -> putLong(key, v)
            is Float -> putFloat(key, v)
            is Boolean -> putBoolean(key, v)
            is Set<*> -> putStringSet(key, v.mapTo(HashSet()) { it.toString() })
        }
    }

    private fun readRecords(ctx: Context, shelf: Shelf, entry: Saf.Entry, folder: String): Int = scratch(ctx) { file ->
        shelf.input(entry.docId).use { raw ->
            try {
                GZIPInputStream(raw).use { zip -> file.outputStream().use { zip.copyTo(it) } }
            } catch (e: EOFException) { throw NotWhole(e) } catch (e: ZipException) { throw NotWhole(e) }
        }
        val saved = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (e: SQLiteException) { throw NotWhole(e) }
        saved.use { db ->
            try {
                if (!db.isDatabaseIntegrityOk) throw NotWhole()
                if (db.version > SavedLibrary.FORMAT) throw SavedSettings.TooNew()
                if (TableRows(db).columns("novels").isEmpty()) throw NotWhole()
            } catch (e: SQLiteException) { throw NotWhole(e) }
            val store = DownloadStore.of(ctx)
            SavedLibrary.restore(TableRows(db), TableRows(store.writableDatabase), folder, Saf.rootId(Uri.parse(folder)))
                .also { store.clearAllChapterLists(folder) }
        }
    }

    /* A cover that can't be read is left: the app finds most of them again. */
    private fun readCovers(ctx: Context, shelf: Shelf) {
        for (e in shelf.covers()) {
            val here = DownloadEngine.coverFile(ctx, e.name.removeSuffix(".jpg"))
            if (here.length() == e.size && e.size > 0) continue
            try {
                val bytes = shelf.input(e.docId).use { it.readBytes() }
                if (!Covers.isPicture(bytes)) continue
                here.parentFile?.mkdirs()
                val part = File(here.path + Zips.PART)
                part.writeBytes(bytes)
                if (!part.renameTo(here)) part.delete()
            } catch (ex: Exception) {}
        }
    }

    /* ---- writing ---- */

    /* What the database had been through when its records were last saved. */
    private var savedChanges = -1L

    /* Bring the folder's copy up to date. Writes only what changed, so it can
       be called often. A failure is left for the next call. */
    @Synchronized
    fun save(ctx: Context) {
        val prefs = ctx.appPrefs
        val folder = prefs.libraryFolder ?: return
        try {
            DownloadStore.of(ctx).writableDatabase   // as in open
            if (prefs.getString(OPENED_KEY, null) != folder || !Saf.hasGrant(ctx.contentResolver, folder)) return
            val shelf = Shelf.find(ctx, Uri.parse(folder)) ?: Shelf.make(ctx, Uri.parse(folder))
            val there = shelf.text(Kept.SETTINGS)?.let { SavedSettings.parse(it) }
            val records = shelf.entry(Kept.RECORDS)
            /* Not ours to write over: sync reads them in first. */
            val othersSettings = if (there == null) records != null else there.owner != owner(ctx)
            if (othersSettings) return
            /* Someone else's records, whose settings were read in before
               these had arrived. */
            if (records != null && !isExpected(records.size, prefs.getString(SIZE_KEY, null))) {
                prefs.edit().remove(OPENED_KEY).commitOrThrow()
                return
            }
            shelf.sweep()
            shelf.hideCovers()
            val now = current(ctx)
            /* settings first: they say whose the records beside them are */
            if (now != there) shelf.replace(Kept.SETTINGS) { it.write(now.toJson().toByteArray()) }
            saveRecords(ctx, shelf, folder)
            saveCovers(ctx, shelf, folder)
        } catch (e: Exception) {
            log("could not save the library in its folder (${e.message})")
        }
    }

    /* `sizes` is what the records file may measure: the old and the new one
       while a replacement is under way, since one cut short leaves either;
       then what the folder told and what was written. -1 is a size the phone
       won't tell. */
    internal fun isExpected(size: Long, sizes: String?): Boolean =
        size < 0 || sizes.orEmpty().split(' ').any { it == size.toString() }

    private fun saveRecords(ctx: Context, shelf: Shelf, folder: String) {
        val prefs = ctx.appPrefs
        val live = TableRows(DownloadStore.of(ctx).writableDatabase)
        val changes = live.changes()
        val hash = prefs.getString(HASH_KEY, null)
        val there = shelf.entry(Kept.RECORDS) != null
        if (there && hash != null && changes == savedChanges) return
        scratch(ctx) { file ->
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.version = SavedLibrary.FORMAT
                SavedLibrary.save(live, TableRows(db), folder, Saf.rootId(Uri.parse(folder)))
            }
            val made = sha256(file)
            if (!there || made != hash) {
                val packed = File(file.path + ".gz")
                try {
                    GZIPOutputStream(packed.outputStream()).use { zip -> file.inputStream().use { it.copyTo(zip) } }
                    /* What the folder tells is what is compared later, but it can
                       be missing or late, so the size written always counts too. */
                    fun sizes() = listOfNotNull(shelf.entry(Kept.RECORDS)?.size, packed.length()).joinToString(" ")
                    prefs.edit().putString(SIZE_KEY, sizes()).commitOrThrow()
                    shelf.replace(Kept.RECORDS) { out -> packed.inputStream().use { it.copyTo(out) } }
                    prefs.edit().putString(HASH_KEY, made).putString(SIZE_KEY, sizes()).commitOrThrow()
                } finally {
                    packed.delete()
                }
            }
        }
        savedChanges = changes
    }

    private fun saveCovers(ctx: Context, shelf: Shelf, folder: String) {
        val store = DownloadStore.of(ctx)
        val slugs = store.novels(folder).mapTo(HashSet()) { it.slug }.apply { addAll(store.chapterSlugs(folder)) }
        val there = shelf.covers().associateBy { it.name }
        for (slug in slugs) {
            val here = DownloadEngine.coverFile(ctx, slug)
            val old = there[here.name]
            if (!here.exists() || old?.size == here.length()) continue
            shelf.putCover(here, old)
        }
        for ((name, e) in there) if (name.removeSuffix(".jpg") !in slugs) shelf.delete(e.docId)
    }

    /* ---- the pieces ---- */

    /* This install, made up once. Not the phone: an app installed again has
       nothing, and must take its own old file for someone else's. */
    private fun owner(ctx: Context): String {
        val prefs = ctx.appPrefs
        prefs.getString(OWNER_KEY, null)?.let { return it }
        return UUID.randomUUID().toString().also { prefs.edit().putString(OWNER_KEY, it).commitOrThrow() }
    }

    private fun <T> scratch(ctx: Context, work: (File) -> T): T {
        val file = File(ctx.cacheDir, "library-file.db")
        SQLiteDatabase.deleteDatabase(file)
        try { return work(file) } finally { SQLiteDatabase.deleteDatabase(file) }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun log(msg: String) = DownloadService.appendLog("library: $msg")

    private class TableRows(private val db: SQLiteDatabase) : SavedLibrary.Db {
        override fun columns(table: String): List<String> {
            val out = ArrayList<String>()
            rows("PRAGMA table_info($table)") { out.add(it[1] as String) }
            return out
        }

        override fun rows(sql: String, vararg args: String, row: (List<Any?>) -> Unit) =
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) row(List(c.columnCount) { i ->
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                        else -> c.getString(i)
                    }
                })
            }

        override fun exec(sql: String, vararg args: Any?) = db.execSQL(sql, args)

        override fun transaction(work: () -> Unit) {
            db.beginTransaction()
            try {
                work()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        /* Rows written since the app started. In a transaction, so the
           connection that does the writing is the one that answers. */
        fun changes(): Long {
            var n = 0L
            transaction { rows("SELECT total_changes()") { n = it[0] as Long } }
            return n
        }
    }

    /* The novel-library folder, as it was when last listed. */
    private class Shelf(private val cr: ContentResolver, private val tree: Uri, private val dirId: String) {

        private var files = Saf.children(cr, tree, dirId)

        /* The new one first: it is whole, and newer than the one it was about
           to take the place of. */
        fun entry(kept: Kept): Saf.Entry? = named(kept.fresh) ?: named(kept.file)

        private fun named(name: String) = files.firstOrNull { !it.isDir && it.name == name }

        private fun uri(docId: String) = DocumentsContract.buildDocumentUriUsingTree(tree, docId)

        fun input(docId: String) = cr.openInputStream(uri(docId)) ?: throw IOException("could not open a saved file")

        fun text(kept: Kept): String? = entry(kept)?.let { e -> input(e.docId).use { it.readBytes() }.toString(Charsets.UTF_8) }

        fun delete(docId: String) = Saf.delete(cr, tree, docId)

        /* half-written files from a save that was cut short */
        fun sweep() {
            val covers = files.firstOrNull { it.isDir && it.name == COVERS }?.let { Saf.children(cr, tree, it.docId) }
            for (e in files + covers.orEmpty()) if (!e.isDir && e.name.startsWith(Zips.PART_HEAD)) delete(e.docId)
        }

        fun replace(kept: Kept, write: (java.io.OutputStream) -> Unit) {
            settle(kept)
            Zips.writeUnder(cr, uri(dirId), Zips.partName(kept.fresh), kept.fresh, kept.mime, write = write)
            files = Saf.children(cr, tree, dirId)
            settle(kept)
        }

        /* Give the new file the plain name. Left undone, it is still the one
           that gets read. */
        private fun settle(kept: Kept) {
            val fresh = named(kept.fresh) ?: return
            val old = named(kept.file)
            if (old != null && !delete(old.docId)) throw IOException("could not replace ${kept.file}")
            Saf.rename(cr, tree, fresh.docId, kept.file) ?: throw IOException("could not name ${kept.file}")
            files = Saf.children(cr, tree, dirId)
        }

        fun hideCovers() {
            Saf.hideFromGallery(cr, tree, dirId, files.map { it.name })
        }

        fun setAside() {
            val at = System.currentTimeMillis()
            for (kept in Kept.entries) for (name in listOf(kept.fresh, kept.file)) {
                val e = named(name) ?: continue
                Saf.rename(cr, tree, e.docId, "old-$at-$name") ?: throw IOException("could not set $name aside")
            }
        }

        fun covers(): List<Saf.Entry> {
            val dir = files.firstOrNull { it.isDir && it.name == COVERS } ?: return emptyList()
            return Saf.children(cr, tree, dir.docId).filter { !it.isDir && it.name.endsWith(".jpg") && !it.name.startsWith(Zips.PART_HEAD) }
        }

        fun putCover(cover: File, old: Saf.Entry?) {
            val parent = files.firstOrNull { it.isDir && it.name == COVERS }?.docId ?: makeDir(cr, tree, dirId, COVERS)
                .also { files = Saf.children(cr, tree, dirId) }
            if (old != null && !delete(old.docId)) return
            Zips.writeUnder(cr, uri(parent), Zips.partName(cover.name), cover.name, "image/jpeg") { out ->
                cover.inputStream().use { it.copyTo(out) }
            }
        }

        companion object {
            /* Throws when the folder can't be listed, which is not the same
               as there being nothing in it. */
            fun find(ctx: Context, tree: Uri): Shelf? =
                Saf.children(ctx.contentResolver, tree, Saf.rootId(tree), includeSize = false)
                    .firstOrNull { it.isDir && it.name == DIR }
                    ?.let { Shelf(ctx.contentResolver, tree, it.docId) }

            fun make(ctx: Context, tree: Uri) =
                Shelf(ctx.contentResolver, tree, makeDir(ctx.contentResolver, tree, Saf.rootId(tree), DIR))

            private fun makeDir(cr: ContentResolver, tree: Uri, parentId: String, name: String): String {
                val made = DocumentsContract.createDocument(
                    cr, DocumentsContract.buildDocumentUriUsingTree(tree, parentId),
                    DocumentsContract.Document.MIME_TYPE_DIR, name,
                ) ?: throw IOException("could not make the folder $name")
                /* a taken name is minted, not refused */
                if (Zips.docName(cr, made).let { it != null && it != name }) {
                    Saf.delete(cr, made)
                    throw IOException("could not make the folder $name")
                }
                return DocumentsContract.getDocumentId(made)
            }
        }
    }
}
