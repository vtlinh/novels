package dev.vtlinh.noveldownloader

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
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

    fun setRead(ctx: Context, slug: String, read: Boolean) {
        prefs(ctx).edit()
            .putBoolean(ChapterImages.readKey(slug), read)
            .remove(ASKED_PREFIX + slug)
            .apply()
        if (read) start(ctx)
    }

    /* The reader asked for this chapter's picture. */
    fun asked(ctx: Context, slug: String, chapter: String) = locks.withLock(slug) {
        if (ChapterImages.novelRead(ctx, slug)) {
            prefs(ctx).edit().putStringSet(ASKED_PREFIX + slug, askedFor(ctx, slug) + chapter).apply()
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

    /* Which pictures go, given what the novel's pictures folder really
       holds. `ownFolder` says that folder is on record as this novel's
       rather than guessed from its title. Only then may a picture be
       found by name (its folder was renamed, so the stored id is old) or
       be taken as gone: a guessed folder can be another novel's, and its
       files have the same names. Nor is a picture gone because the folder
       lists nothing at all: storage out of reach can look like that. */
    fun removals(
        pictures: List<ChapterImage>,
        asked: Set<String>,
        files: List<Saf.Entry>,
        ownFolder: Boolean,
    ): List<Removal> {
        val (stay, go) = pictures.partition { it.chapter in asked }
        val stayIds = stay.map { it.image }.toSet()
        val stayNames = stay.map { it.image.substringAfterLast('/') }.toSet()
        val free = files.filter { !it.isDir && it.docId !in stayIds && it.name !in stayNames }
        val goneIfMissing = ownFolder && files.isNotEmpty()
        return go.mapNotNull { picture ->
            val name = picture.image.substringAfterLast('/')
            val file = free.firstOrNull { it.docId == picture.image }
                ?: free.firstOrNull { ownFolder && it.name == name }
            if (file == null && !goneIfMissing) null else Removal(picture.image, file?.docId)
        }
    }

    private fun sweep(ctx: Context) {
        val folder = prefs(ctx).getString("tree", "") ?: ""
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
                log("could not remove the pictures of $slug (${e.message})")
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
        val recorded = store.dirNameFor(folder, slug)
        val dirName = recorded ?: store.dirNameOrGuess(folder, slug, "")
        /* A folder that cannot be listed says nothing about what is in
           it, so every record stays for the next try. */
        val files = Saf.childrenOrNull(
            ctx.contentResolver, tree, ChapterImages.imageDocId(Saf.rootId(tree), dirName, ""),
            includeSize = false,
        ) ?: return
        var removed = 0
        for (r in removals(pictures, asked, files, ownFolder = recorded != null)) {
            /* marked unread, or a download started, since we began */
            if (!isDue(ctx, slug, url)) break
            if (r.docId != null && !delete(ctx, tree, r.docId)) continue
            store.forgetPicture(folder, slug, r.image)
            removed++
        }
        if (removed > 0) {
            store.forgetDiskBytes(folder, slug)
            log("$slug is marked as read, removed $removed picture(s)")
        }
    }

    private fun delete(ctx: Context, tree: Uri, docId: String): Boolean = try {
        DocumentsContract.deleteDocument(
            ctx.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, docId),
        )
    } catch (e: Exception) { false }

    private fun askedFor(ctx: Context, slug: String): Set<String> =
        prefs(ctx).getStringSet(ASKED_PREFIX + slug, null) ?: emptySet()

    private fun log(msg: String) = DownloadService.appendLog("image: $msg")

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
}
