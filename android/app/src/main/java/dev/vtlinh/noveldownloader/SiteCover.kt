package dev.vtlinh.noveldownloader

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/* The cover a site's novel page shows, saved into the file the library, the
   novel page and read-aloud display. */
object SiteCover {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /* Every address the page gives for its cover, in the order to try them,
       and the site that shows it. truyenfull.live gives link previews one
       address and its own page another, and for some novels the first serves
       an empty file. Its image server refuses (403) anyone who does not say
       they came from the site. */
    data class Link(val urls: List<String>, val referer: String)

    fun link(doc: Document): Link? {
        val urls = listOfNotNull(
            doc.selectFirst("meta[property=og:image]")?.absUrl("content"),
            doc.selectFirst(".book img")?.absUrl("src"),
        ).filter { it.isNotEmpty() }.distinct()
        if (urls.isEmpty()) return null
        val site = doc.baseUri().toHttpUrlOrNull()?.resolve("/") ?: return null
        return Link(urls, site.toString())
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
            val image = firstPicture(link.urls, Covers::isPicture) { download(it, link.referer) }
            return BookCoverFetch.fromSite(context, slug, image)
        } catch (e: Exception) {
            log("Could not download the cover picture — ${e.message}")
            return false
        }
    }

    /* asked for by `fill` since the app started */
    private val asked = ConcurrentHashMap.newKeySet<String>()

    /* Reads the page of a novel that has no cover, and saves the cover and
       the details the page gives. The status check skips a finished novel for
       good, so without this one that came without a cover stays without.

       Asked once per app run, whatever the answer: a novel its site no longer
       has, or has no cover for, would otherwise be asked about each time the
       Library is drawn. */
    suspend fun fill(context: Context, store: DownloadStore, folder: String, rec: NovelRec, display: String): Boolean {
        for (url in NovelCheck.candidates(rec.url, rec.slug)) {
            val site = Sites.forUrl(url) ?: continue
            if (url in asked) continue
            /* when the site asks the app to wait, leave this novel for a later turn */
            if (!Pace.await(site) { Pace.heldFor(site) > 0 }) return false
            asked.add(url)
            val info = try {
                NovelPageInfo.fetch(url)
            } catch (e: Exception) {
                null
            } finally {
                Pace.release(site)
            } ?: continue
            /* the recorded address is this novel; a guessed one has to show it */
            if (url != rec.url && !Extractor.sameNovelTitle(info.title.orEmpty(), rec.title.ifEmpty { display })) continue
            try {
                info.save(store, folder, rec.slug)
            } catch (e: Exception) {
                DownloadService.appendLog("· ${rec.slug}: could not save the novel's details — ${e.message}")
            }
            return save(context, rec.slug, info.cover) { DownloadService.appendLog("· ${rec.slug}: $it") }
        }
        return false
    }

    /* The first address that serves a picture. Throws what the last one did
       wrong when none does. */
    internal fun firstPicture(
        urls: List<String>,
        isPicture: (ByteArray) -> Boolean,
        get: (String) -> ByteArray,
    ): ByteArray {
        var problem: Exception = IOException("the site did not send a picture")
        for (url in urls) {
            try {
                val image = get(url)
                if (isPicture(image)) return image
            } catch (e: Exception) {
                problem = e
            }
        }
        throw problem
    }

    private fun download(url: String, referer: String): ByteArray {
        val request = Request.Builder().url(url)
            .header("User-Agent", DownloadEngine.UA)
            .header("Referer", referer)
            .build()
        client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.byteStream()?.let { BookBytes.readLimited(it, BookBytes.MAX_PICTURE) }
                ?: throw IOException("the picture is too large")
        }
    }
}
