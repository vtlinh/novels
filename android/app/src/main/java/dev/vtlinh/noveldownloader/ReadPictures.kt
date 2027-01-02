package dev.vtlinh.noveldownloader

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/* A novel marked as read keeps its chapters and its cover, not the
   pictures made for its chapters. Only a picture the reader asks for
   after marking it stays.

   The sweep works from what is stored, not from the tap, so a removal
   the app was closed in the middle of is finished the next time it
   opens, and novels marked before this existed are covered too. */
object ReadPictures {

    /* The chapters whose picture the reader asked for since marking the
       novel as read. A string set. */
    const val ASKED_PREFIX = "readPicturesAsked:"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /* By slug. A picture saved on the app's own initiative, a chapter
       being asked for and the removal take turns, so none of them acts
       on what another is about to change. */
    private val locks = KeyedLocks()

    private val reported = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun setRead(ctx: Context, slug: String, read: Boolean) {
        ctx.appPrefs.edit()
            .putBoolean(ChapterImages.readKey(slug), read)
            .remove(ASKED_PREFIX + slug)
            .apply()
        if (read) start(ctx)
    }

    /* The reader asked for this chapter's picture. */
    fun asked(ctx: Context, slug: String, chapter: String) = locks.withLock(slug) {
        if (ChapterImages.novelRead(ctx, slug)) {
            ctx.appPrefs.edit().putStringSet(ASKED_PREFIX + slug, askedFor(ctx, slug) + chapter).apply()
        }
    }

    /* Whether this chapter may have a picture at all. */
    fun allowed(ctx: Context, slug: String, chapter: String): Boolean =
        !ChapterImages.novelRead(ctx, slug) || chapter in askedFor(ctx, slug)

    /* Runs `save` if the chapter may still have a picture. */
    fun saveIfAllowed(ctx: Context, slug: String, chapter: String, save: () -> Unit): Boolean =
        locks.withLock(slug) {
            val ok = allowed(ctx, slug, chapter)
            if (ok) save()
            ok
        }

    /* Runs `work` while nothing else here changes the novel's pictures. */
    fun <T> withPictures(slug: String, work: () -> T): T = locks.withLock(slug, work)

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch { sweep(app) }
    }

    /* A book that came as one file keeps its pictures: they are the
       book's own illustrations, and nothing could make them again. An
       address no current site answers for might be such a book, so it
       keeps them too. No address is a novel found in the folder. A
       novel being downloaded waits, because its chapters and their
       pictures may be moving to new names. */
    fun due(read: Boolean, url: String, busy: Boolean): Boolean =
        read && !busy && (url.isEmpty() || Sites.forUrl(url)?.servesFiles == false)

    /* A picture to let go of. `docId` is its file; null when the file is
       already gone and only the record is left. */
    data class Removal(val image: String, val docId: String?)

    /* Which pictures go. `folders` is what each pictures folder that could
       be read holds, by its document id. `own` is the one in the folder on
       record as this novel's, null when none is on record: a folder guessed
       from the title can be another novel's, whose files have the same
       names. Only in its own folder may a picture be found by name (the
       folder was renamed, so the stored id is old). A picture is gone when
       its novel's own folder was read and does not hold it, or, with none
       on record, the folder it was saved in. */
    fun removals(
        pictures: List<ChapterImage>,
        asked: Set<String>,
        folders: Map<String, List<Saf.Entry>>,
        own: String?,
    ): List<Removal> {
        /* chapters can share a file, and it stays while one of them keeps it */
        val kept = pictures.filter { it.chapter in asked }.mapTo(HashSet()) { it.image }
        val (stay, go) = pictures.partition { it.image in kept }
        val stayIds = stay.map { it.image }.toSet()
        val stayNames = stay.map { it.image.substringAfterLast('/') }.toSet()
        /* A kept picture is known by name too, in its own folder, or in any
           while that is not on record. */
        val free = folders.mapValues { (id, files) ->
            files.filter {
                !it.isDir && it.docId !in stayIds && !((own == null || id == own) && it.name in stayNames)
            }
        }
        val byId = free.values.flatten().associateBy { it.docId }
        val ownByName = free[own].orEmpty().associateBy { it.name }
        return go.mapNotNull { picture ->
            val file = byId[picture.image] ?: ownByName[picture.image.substringAfterLast('/')]
            val goneIfMissing = (own ?: ChapterImages.picturesFolderOf(picture.image)) in folders
            if (file == null && !goneIfMissing) null else Removal(picture.image, file?.docId)
        }
    }

    private fun sweep(ctx: Context) {
        val folder = ctx.appPrefs.libraryFolder.orEmpty()
        if (folder.isEmpty()) return
        val store = DownloadStore.of(ctx)
        val novels = try {
            val recs = store.novels(folder)
            /* the library also lists novels known only by their chapters */
            val known = recs.map { it.slug }.toSet()
            recs.map { it.slug to it.url } +
                store.chapterSlugs(folder).filter { it !in known }.map { it to "" }
        } catch (e: Exception) {
            log("could not list read novels (${e.message})")
            return
        }
        for ((slug, url) in novels) {
            if (!isDue(ctx, slug, url)) continue
            try {
                locks.withLock(slug) { removeFrom(ctx, store, folder, slug, url) }
            } catch (e: Exception) {
                logOnce("could not remove the pictures of $slug (${e.message})")
            }
        }
    }

    private fun isDue(ctx: Context, slug: String, url: String): Boolean =
        due(ChapterImages.novelRead(ctx, slug), url, DownloadService.isBusy(Ownership.normKey(slug)))

    private fun removeFrom(ctx: Context, store: DownloadStore, folder: String, slug: String, url: String) {
        val asked = askedFor(ctx, slug)
        val pictures = store.chapterImages(folder, slug)
        if (pictures.all { it.chapter in asked }) return
        val tree = Uri.parse(folder)
        val own = store.dirNameFor(folder, slug)
            ?.let { ChapterImages.imageDocId(Saf.rootId(tree), it, "") }
        /* a novel's folder is not always on record, its pictures are */
        val others = store.picturesOfOthers(folder, slug)
        val folders = HashMap<String, List<Saf.Entry>>()
        val saved = pictures.mapNotNull { ChapterImages.picturesFolderOf(it.image) }.distinct()
            .filter { it == own || !isAnothers(store, folder, slug, it) }
        for (id in (saved + own).filterNotNull().distinct()) {
            filesIn(ctx, tree, id)?.let { files -> folders[id] = files.filter { it.docId !in others } }
        }
        var removed = 0
        for (r in removals(pictures, asked, folders, own)) {
            /* marked unread, or a download started, since we began */
            if (!isDue(ctx, slug, url)) break
            if (r.docId != null && !Saf.delete(ctx.contentResolver, tree, r.docId)) continue
            store.forgetPicture(folder, slug, r.image)
            removed++
        }
        if (removed > 0) {
            store.forgetDiskBytes(folder, slug)
            log("$slug is marked as read, removed $removed picture(s)")
        } else if (folders.isEmpty()) {
            logOnce("the pictures folder of $slug was not found, so its pictures were left alone")
        }
    }

    /* A novel can take the folder name an earlier one gave up, and its
       files then have the very ids the earlier one's old records hold. */
    internal fun isAnothers(store: DownloadStore, folder: String, slug: String, picturesId: String): Boolean {
        val dir = picturesId.substringBeforeLast('/').substringAfterLast('/')
        val me = Ownership.normKey(slug)
        /* a novel known only by its chapters has no folder name at all */
        val byChapters = store.chapterSlugs(folder).filter { Ownership.normKey(it) == Ownership.normKey(dir) }
        return (store.slugsInDir(folder, dir) + byChapters).any { Ownership.normKey(it) != me }
    }

    /* What a pictures folder holds, null when that cannot be told. Asked of
       the novel's folder first: that one always holds chapters, so an empty
       answer means the storage is out of reach, and one without a pictures
       folder means the pictures are gone. */
    private fun filesIn(ctx: Context, tree: Uri, picturesId: String): List<Saf.Entry>? {
        fun list(id: String) = Saf.childrenOrNull(ctx.contentResolver, tree, id, includeSize = false)
        val novel = list(picturesId.substringBeforeLast('/'))
        return when {
            novel.isNullOrEmpty() -> null
            novel.none { it.isDir && it.name == Scenes.DIR } -> emptyList()
            else -> list(picturesId)
        }
    }

    private fun askedFor(ctx: Context, slug: String): Set<String> =
        ctx.appPrefs.getStringSet(ASKED_PREFIX + slug, null) ?: emptySet()

    /* The sweep runs each time the app opens, and the log is short. */
    private fun logOnce(msg: String) {
        if (reported.add(msg)) log(msg)
    }

    private fun log(msg: String) = DownloadService.appendLog("image: $msg")
}
