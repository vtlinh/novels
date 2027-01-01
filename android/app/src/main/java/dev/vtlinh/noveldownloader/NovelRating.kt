package dev.vtlinh.noveldownloader

import android.content.SharedPreferences
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import kotlin.math.roundToInt

/* Personal novel ranking: full stars only, 1..MAX. Stored in the same prefs
   bag as finished marks. Tapping the star already set clears the rating,
   which hands the stars back to the site's rating (see effective). */
object NovelRating {

    const val MAX = 10

    const val PREF_PREFIX = "novelRating:"

    private fun key(slug: String) = PREF_PREFIX + slug

    fun get(prefs: SharedPreferences, slug: String): Int =
        prefs.getInt(key(slug), 0).coerceIn(0, MAX)

    fun set(prefs: SharedPreferences, slug: String, stars: Int) {
        val v = stars.coerceIn(0, MAX)
        prefs.edit().apply {
            if (v <= 0) remove(key(slug)) else putInt(key(slug), v)
        }.apply()
    }

    /* Pure toggle rule: tap N when already N → clear; otherwise set to N. */
    fun next(current: Int, tapped: Int): Int {
        val want = tapped.coerceIn(1, MAX)
        return if (current.coerceIn(0, MAX) == want) 0 else want
    }

    /* The stars a novel shows and is judged by: the user's own once set,
       until then the site's readers' rating to the nearest whole star.
       `site` is out of 10; -1 (not read yet) and 0 (none) give 0. */
    fun effective(own: Int, site: Double): Int = when {
        own > 0 -> own.coerceIn(1, MAX)
        site > 0 -> site.roundToInt().coerceIn(1, MAX)
        else -> 0
    }

    fun effective(prefs: SharedPreferences, rec: NovelRec): Int =
        effective(get(prefs, rec.slug), rec.siteRating)

    /* Tap star N: set to N, or clear if it was already N. Returns the new value. */
    fun toggle(prefs: SharedPreferences, slug: String, stars: Int): Int {
        val n = next(get(prefs, slug), stars)
        set(prefs, slug, n)
        return n
    }

    /* Compact "8★" for the library row — a count, not a row of ten stars. */
    fun bar(stars: Int): String {
        val n = stars.coerceIn(0, MAX)
        return "${n}★"
    }
}

/* Everything the novel-info header wants, scraped from one novel page. */
data class NovelPageInfo(
    val title: String? = null,
    val author: String? = null,
    val altNames: String? = null,
    val genres: String? = null,
    val source: String? = null,
    val description: String? = null,
    val statusLabel: String? = null,
    /* the page's readers' rating out of 10; 0 when the page was read and
       prints none, null when no page was read */
    val rating: Double? = null,
    val cover: SiteCover.Link? = null,
) {
    /* A field the page left out keeps what is stored — see setNovelInfo. */
    fun save(store: DownloadStore, folder: String, slug: String) = store.setNovelInfo(
        folder, slug,
        author = author,
        altNames = altNames,
        genres = genres,
        source = source,
        description = description,
        statusLabel = statusLabel,
        siteRating = rating,
    )

    companion object {
        private val client by lazy { SiteHttp.newClient() }

        fun from(site: Site, doc: Document) = NovelPageInfo(
            title = site.title(doc)?.let { Extractor.stripAuthor(it, site.author(doc)) },
            author = site.author(doc),
            altNames = site.alternativeNames(doc),
            genres = site.genres(doc),
            source = site.source(doc),
            description = site.description(doc),
            statusLabel = site.statusLabel(doc)
                ?: if (site.isCompleted(doc)) "Completed" else null,
            rating = site.rating(doc) ?: 0.0,
            cover = SiteCover.link(doc),
        )

        /* Fetch the novel page and scrape its info. Null on network / unsupported. */
        fun fetch(url: String): NovelPageInfo? {
            val site = Sites.forUrl(url) ?: return null
            val (base, _) = site.normalize(url)
            /* the site asked the app to wait: one more request now would
               only add to what it is turning away */
            if (Pace.heldFor(site) > 0) return null
            val sentAt = Pace.now()
            val res = SiteHttp.page(client, base)
            /* a refusal here closes the gate for the downloads too */
            SiteHttp.report(site, res, sentAt)
            val html = res.body ?: return null
            return from(site, Jsoup.parse(html, base))
        }
    }
}
