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
   pictures made for its chapters.

   The sweep works from what is stored, not from the tap, so a removal
   the app was closed in the middle of is finished the next time it
   opens, and novels marked before this existed are covered too. Each
   mark is swept once: a picture the reader asks for afterwards stays. */
object ReadPictures {

    /* This novel's pictures are already gone for its current read mark. */
    const val SWEPT_PREFIX = "readPicturesSwept:"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /* Held for one novel's removal and for each picture saved on the
       app's own initiative, so a save that began before the novel was
       marked cannot land after its pictures were removed. */
    private val lock = Any()

    fun setRead(ctx: Context, slug: String, read: Boolean) {
        prefs(ctx).edit()
            .putBoolean(ChapterImages.readKey(slug), read)
            .remove(SWEPT_PREFIX + slug)
            .apply()
        if (read) start(ctx)
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch { sweep(app) }
    }

    /* A book that came as one file keeps its pictures: they are the
       book's own illustrations, and nothing could make them again.
       A novel being downloaded waits, because its chapters and their
       pictures may be moving to new names. */
    fun due(read: Boolean, swept: Boolean, url: String, busy: Boolean): Boolean =
        read && !swept && !busy && !ImportedBook.fromFile(url)

    /* Runs `save` unless the novel is marked as read. */
    fun saveUnlessRead(ctx: Context, slug: String, save: () -> Unit): Boolean =
        synchronized(lock) {
            if (ChapterImages.novelRead(ctx, slug)) return false
            save()
            true
        }

    private fun sweep(ctx: Context) {
        val folder = prefs(ctx).getString("tree", "") ?: ""
        if (folder.isEmpty()) return
        try {
            val tree = Uri.parse(folder)
            /* With the folder out of reach every picture looks gone, and
               forgetting them then would leave the files behind for good. */
            if (!Saf.exists(ctx.contentResolver, tree, Saf.rootId(tree))) return
            for (rec in DownloadStore.of(ctx).novels(folder)) {
                synchronized(lock) { if (isDue(ctx, rec)) removeAll(ctx, folder, tree, rec) }
            }
        } catch (e: Exception) {
            DownloadService.appendLog("image: could not remove pictures of read novels (${e.message})")
        }
    }

    private fun isDue(ctx: Context, rec: NovelRec): Boolean {
        val prefs = prefs(ctx)
        return due(
            read = ChapterImages.novelRead(prefs, rec.slug),
            swept = prefs.getBoolean(SWEPT_PREFIX + rec.slug, false),
            url = rec.url,
            busy = DownloadService.isBusy(Ownership.normKey(rec.slug)),
        )
    }

    private fun removeAll(ctx: Context, folder: String, tree: Uri, rec: NovelRec) {
        val store = DownloadStore.of(ctx)
        val pictures = store.chapterImages(folder, rec.slug)
        val dirName = store.dirNameOrGuess(folder, rec.slug, rec.title)
        var removed = 0
        for (picture in pictures) {
            /* marked unread, or a download started, since we began */
            if (!isDue(ctx, rec)) break
            val docId = ChapterImages.resolveImageDocId(Saf.rootId(tree), dirName, picture.image)
            if (!deleteFile(ctx, tree, docId)) continue
            store.forgetPicture(folder, rec.slug, picture.image)
            removed++
        }
        if (removed > 0) {
            store.forgetDiskBytes(folder, rec.slug)
            DownloadService.appendLog("image: ${rec.title} is marked as read, removed $removed of ${pictures.size} picture(s)")
        }
        if (removed == pictures.size && ChapterImages.novelRead(ctx, rec.slug)) {
            prefs(ctx).edit().putBoolean(SWEPT_PREFIX + rec.slug, true).apply()
        }
    }

    /* True when the file is gone, whoever removed it. */
    private fun deleteFile(ctx: Context, tree: Uri, docId: String): Boolean {
        val deleted = try {
            DocumentsContract.deleteDocument(
                ctx.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, docId),
            )
        } catch (e: Exception) { false }
        return deleted || !Saf.exists(ctx.contentResolver, tree, docId)
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
}
