package dev.vtlinh.noveldownloader

import android.content.Context
import android.graphics.Bitmap
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.util.concurrent.TimeUnit

/* Saves a cover into the file the library, the novel page, and read-aloud
   already display. The picture inside an EPUB or a Kindle file wins. Otherwise
   the title, author, and ISBN are looked up. A book that has none is
   remembered, so the library does not ask again every time it opens. */
object BookCoverFetch {

    private const val UA = "NovelDownloader cover lookup (https://github.com/vtlinh/novels)"

    /* Open Library answers a missing cover with a tiny blank image and a
       normal 200; anything smaller than this is no cover. */
    private const val MIN_SIDE = 40

    internal val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /* looked up since the app started, or being looked up now */
    private val tried = java.util.Collections.synchronizedSet(HashSet<String>())

    /* Call this while the file is still in hand: the library keeps a book's
       chapters and not its file. The picture inside the file is kept even if
       a search already saved a different one. */
    fun fromFile(context: Context, slug: String, bytes: ByteArray, displayName: String): Boolean {
        if (slug.isBlank() || bytes.isEmpty()) return false
        val dest = DownloadEngine.coverFile(context, slug)
        val inside = BookCover.embedded(bytes, displayName).firstNotNullOfOrNull { Covers.decodeFitted(it, MIN_SIDE) }
        if (inside != null) return fromUser(context, slug, inside)
        if (Covers.isPicture(dest)) return false
        val id = BookCover.identity(bytes, displayName) ?: return false
        /* a book deleted and added again has a new file to go by */
        allowRetry(context, slug)
        return lookup(context, slug, dest, id)
    }

    /* A book already in the library, looked up from the title and author
       that were stored when it was added. */
    fun forNovel(context: Context, slug: String, title: String, author: String): Boolean {
        if (slug.isBlank() || title.isBlank()) return false
        val dest = DownloadEngine.coverFile(context, slug)
        if (Covers.isPicture(dest)) return false
        if (missed(context, slug)) return false
        val id = BookCover.Identity(title.trim(), author.trim(), null)
        if (BookCover.queries(id).isEmpty()) {
            markMiss(context, slug)
            return false
        }
        return lookup(context, slug, dest, id)
    }

    /* A cover the reader picked, or the one inside the book. It replaces
       whatever is there; a search only ever fills an empty place, so it
       cannot undo the choice. */
    fun fromUser(context: Context, slug: String, cover: Bitmap): Boolean {
        val jpeg = java.io.ByteArrayOutputStream()
        if (!cover.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)) return false
        return write(DownloadEngine.coverFile(context, slug), jpeg.toByteArray(), onlyIfAbsent = false)
    }

    /* The cover from the novel's own page. Only fills an empty place, as a
       search does. */
    internal fun fromSite(context: Context, slug: String, image: ByteArray): Boolean =
        write(DownloadEngine.coverFile(context, slug), image, onlyIfAbsent = true)

    /* What the book is searched by changed, so an earlier search that found
       nothing no longer says anything. */
    fun allowRetry(context: Context, slug: String) {
        clearMiss(context, slug)
        tried.remove(slug)
    }

    private fun lookup(context: Context, slug: String, dest: File, id: BookCover.Identity): Boolean {
        if (!tried.add(slug)) return false
        val net = Net()
        val image = try {
            BookCover.resolve(id, { Covers.isPicture(it, MIN_SIDE) }, net::get)
        } catch (e: BookCover.Throttle) {
            return false
        }
        if (image != null) return write(dest, image, onlyIfAbsent = true)
        if (!net.failed) markMiss(context, slug)
        return false
    }

    private class Net {
        var failed = false

        fun get(url: String): ByteArray? = try {
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            client.newCall(req).execute().use { r ->
                when (r.code) {
                    403, 429 -> throw BookCover.Throttle()
                    404, 410 -> null
                    else -> answer(url, r) ?: null.also { failed = true }
                }
            }
        } catch (e: BookCover.Throttle) {
            throw e
        } catch (e: Exception) {
            failed = true
            null
        }

        /* Null for an answer that says nothing about the book: an error, a
           file too big to be a cover, or a page where a search result should be. */
        private fun answer(url: String, r: Response): ByteArray? {
            if (!r.isSuccessful) return null
            val bytes = BookBytes.readLimited(r.body?.byteStream() ?: return null, BookBytes.MAX_PICTURE)
            val search = url.contains("search.json") || url.contains("googleapis.com/books")
            val start = bytes?.firstOrNull { !it.toInt().toChar().isWhitespace() }?.toInt()?.toChar()
            return bytes.takeIf { !search || start == '{' || start == '[' }
        }
    }

    /* One at a time: a search finishing while the reader saves a cover
       shares the .part name, and must see that the place is taken. A file
       that is not a picture does not take it. */
    @Synchronized
    private fun write(dest: File, bytes: ByteArray, onlyIfAbsent: Boolean): Boolean {
        if (onlyIfAbsent && Covers.isPicture(dest)) return false
        val tmp = File(dest.parentFile, dest.name + ".part")
        return try {
            dest.parentFile?.mkdirs()
            tmp.writeBytes(bytes)
            tmp.renameTo(dest)
        } catch (e: java.io.IOException) {
            false
        } finally {
            /* gone already when the rename took */
            tmp.delete()
        }
    }

    private fun prefs(context: Context) =
        context.appPrefs

    private fun missed(context: Context, slug: String) =
        prefs(context).getBoolean(BookCover.MISS_PREFIX + slug, false)

    private fun markMiss(context: Context, slug: String) {
        prefs(context).edit().putBoolean(BookCover.MISS_PREFIX + slug, true).apply()
    }

    private fun clearMiss(context: Context, slug: String) {
        prefs(context).edit().remove(BookCover.MISS_PREFIX + slug).apply()
    }
}
