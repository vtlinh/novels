package dev.vtlinh.noveldownloader

import android.content.Context
import java.io.File

/* A book page and its file, fetched by the app's browser and waiting for
   the download to save them. bdebooks.com turns the app's own requests
   away, so the browser fetches both (PageFetch) and leaves them here, under
   the book's slug, for DownloadEngine to take in place of a fetch of its
   own. Taken once: a later download of the same book fetches afresh. */
object BookFiles {

    /* A book saved from its file is never fetched again: there is nothing
       new a second copy could bring. Chapter rows left under the slug count
       too, as they do for a file added from the phone, since saving over
       them would pair the new text with another book's pictures. */
    fun alreadySaved(store: DownloadStore, folder: String, slug: String): Boolean {
        val key = Ownership.normKey(slug)
        return (store.novels(folder).map { it.slug } + store.chapterSlugs(folder))
            .any { Ownership.normKey(it) == key }
    }

    class Staged(val page: String, val file: ByteArray)

    private fun dir(context: Context) = File(context.cacheDir, "bookfiles")

    private fun name(slug: String) = Ownership.normKey(slug)

    fun stage(context: Context, slug: String, page: String, file: ByteArray) {
        val d = dir(context).apply { mkdirs() }
        File(d, name(slug) + ".epub").writeBytes(file)
        File(d, name(slug) + ".html").writeText(page)
    }

    fun take(context: Context, slug: String): Staged? {
        val d = dir(context)
        val file = File(d, name(slug) + ".epub")
        val page = File(d, name(slug) + ".html")
        return try {
            if (!file.exists() || !page.exists()) null else Staged(page.readText(), file.readBytes())
        } catch (e: java.io.IOException) {
            null
        } finally {
            file.delete()
            page.delete()
        }
    }
}
