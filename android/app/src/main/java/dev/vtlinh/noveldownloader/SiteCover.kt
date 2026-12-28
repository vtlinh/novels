package dev.vtlinh.noveldownloader

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import java.io.IOException
import java.util.concurrent.TimeUnit

/* The cover a site's novel page shows, saved into the file the library, the
   novel page and read-aloud display. */
object SiteCover {

    private const val MAX_BYTES = 6_000_000

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /* Where the cover is, and the site that shows it. truyenfull.live's image
       server refuses (403) anyone who does not say they came from the site. */
    data class Link(val url: String, val referer: String)

    fun link(doc: Document): Link? {
        val url = doc.selectFirst("meta[property=og:image]")?.absUrl("content")?.ifEmpty { null }
            ?: doc.selectFirst(".book img")?.absUrl("src")?.ifEmpty { null }
            ?: return null
        val site = doc.baseUri().toHttpUrlOrNull()?.resolve("/") ?: return null
        return Link(url, site.toString())
    }

    /* A file that is not a picture (an error page saved as one) counts as
       missing, or it would keep the real cover out for good. */
    fun missing(context: Context, slug: String): Boolean =
        !Covers.isPicture(DownloadEngine.coverFile(context, slug))

    /* Fills an empty place only. True when a cover was saved; a failure is
       told to `log` and is never fatal. */
    fun save(context: Context, slug: String, link: Link?, log: (String) -> Unit = {}): Boolean {
        if (link == null) return false
        try {
            if (!missing(context, slug)) return false
            DownloadEngine.coverFile(context, slug).delete()
            val image = download(link)
            if (!Covers.isPicture(image)) throw IOException("the site did not send a picture")
            return BookCoverFetch.fromSite(context, slug, image)
        } catch (e: Exception) {
            log("Could not download the cover picture — ${e.message}")
            return false
        }
    }

    private fun download(link: Link): ByteArray {
        val request = Request.Builder().url(link.url)
            .header("User-Agent", DownloadEngine.UA)
            .header("Referer", link.referer)
            .build()
        client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.byteStream()?.let { BookCoverFetch.readLimited(it, MAX_BYTES) }
                ?: throw IOException("the picture is too large")
        }
    }
}
