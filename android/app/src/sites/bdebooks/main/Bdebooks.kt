package dev.vtlinh.noveldownloader.sites

import dev.vtlinh.noveldownloader.FileRequest
import dev.vtlinh.noveldownloader.Site
import dev.vtlinh.noveldownloader.SiteHelp
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI

/* bdebooks.com — a free library of whole ebooks, public-domain classics
   and newer books side by side. Only its English shelf (/en/) is served.

   FILES, NOT CHAPTERS. Every book page offers the book as an EPUB (and a
   PDF, sometimes a MOBI), and the app saves that EPUB rather than reading
   chapter pages: the site's own "Read online" pages are reached by POST
   forms, never by a link a download could follow. A download is a POST of
   go=download.<id> to the book page itself, answered with a redirect to a
   short-lived link to the file. No cookie is needed.

   URLS. A book is "/en/books/<slug>/"; "/en/books/<slug>/read/" is its
   reader. A few words under /en/books/ name lists rather than books.

   THE PAGE. The title is h1.bk-title; the authors are the links in
   p.bkp-byline, which says "No author is recorded" for a magazine issue;
   the blurb and genres sit in the "About this book" panel, present on a
   little over half the pages. The page's JSON-LD description is a
   sentence of the site's own advertising, never the blurb, and is not
   read. */
object Bdebooks : Site {

    override val name = "bdebooks"
    override val headingWord = "Chapter"
    override val english = true

    override val hosts = listOf("bdebooks.com")

    override val blurb = "Free ebooks, old and new, downloaded whole"

    override val servesFiles = true

    override val paginates = false

    override val publishesUnfinished = false

    /* one book file is a few hundred KB to several MB; there is no burst
       to pace, but no reason to hurry the site either */
    override val requestGapMs = 1_000L

    override val startPath = "/en/ebooks/"

    private val urlRe = Regex("^https://(www\\.)?bdebooks\\.com(/|$)", RegexOption.IGNORE_CASE)

    override fun matches(url: String) = urlRe.containsMatchIn(url.trim())

    /* "/en/books/<word>/" pages that are lists of books */
    private val lists = setOf("popular", "recently-added", "featured")

    override fun normalize(url: String): Pair<String, String> {
        val path = try { URI(url.trim()).path.orEmpty() } catch (e: Exception) { "" }
        val segs = path.split('/').filter { it.isNotEmpty() }
        if (segs.size < 3 || segs[0] != "en" || segs[1] != "books") return Pair("", "")
        val slug = segs[2].lowercase()
        if (slug in lists) return Pair("", "")
        return Pair("https://bdebooks.com/en/books/$slug/", slug)
    }

    /* ---- no chapter list: the book comes as one file ---- */

    override val listScope = "bdebooks-has-no-chapter-list"

    override fun listPageUrl(base: String, slug: String, page: Int) = "$base?page=$page"

    override fun isChapterPath(path: String, slug: String) = false

    override fun chapterNumFromUrl(url: String): Int? = null

    override fun maxPage(doc: Document, slug: String) = 1

    override fun chapterContent(doc: Document): Element? = null

    override fun chapterHeading(doc: Document): Element? = null

    /* The EPUB's own form: a button naming the file, posted back to the
       page it is on. */
    override fun bookFile(doc: Document): FileRequest? {
        val go = doc.selectFirst("form[data-bde-format=epub] button[name=go]")
            ?.attr("value")?.trim()?.ifEmpty { null } ?: return null
        val (base, slug) = normalize(doc.location())
        if (slug.isEmpty()) return null
        return FileRequest(base, mapOf("go" to go))
    }

    /* ---- the book page ---- */

    /* Every book here is a finished one. */
    override fun isCompleted(doc: Document) = true

    override fun title(doc: Document) =
        doc.selectFirst("h1.bk-title")?.text()?.trim()?.ifEmpty { null }

    override fun author(doc: Document): String? =
        doc.select("p.bkp-byline a").map { it.text().trim() }.filter { it.isNotEmpty() }
            .joinToString(", ").ifEmpty { null }

    override fun genres(doc: Document): String? =
        doc.select("ul.bkp-tags a").map { it.text().trim() }.filter { it.isNotEmpty() }
            .joinToString(", ").ifEmpty { null }

    override fun description(doc: Document): String? {
        val el = doc.selectFirst(".bkp-desc .bk-prose") ?: return null
        return el.select("p").map { it.text().replace(' ', ' ').trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n").ifEmpty { null }
    }

    /* "5.0 out of 5" over "Ratings: 1"; a book nobody has rated prints
       "No ratings yet" and no score at all. */
    override fun rating(doc: Document): Double? = SiteHelp.scaledRating(
        doc.selectFirst(".bkp-score__num")?.ownText(),
        "5",
        doc.selectFirst(".bkp-score__count")?.text(),
    )
}
