package dev.vtlinh.noveldownloader

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/* Everything the app needs to know about one novel site.

   This was a single class carrying a dozen lambdas, and the knowledge that
   belongs to a site had leaked well past it: the chapter-container selectors
   and the chapter-heading selector lived in Extractor as one combined list,
   the author selector was a shared heuristic in Sites, and the novel-title
   chain was written out three times inside DownloadEngine. Adding a site
   meant editing four files and hoping the shared lists still worked for
   everyone in them — and a selector added for one site silently changed what
   the others extracted.

   One interface, one class per site, one test class per site. The engine and
   the status check talk to this and never to a selector. */
interface Site {

    /* ---- identity ---- */

    val name: String

    /* "Chapter" / "Chương" — what a saved chapter's heading line is called */
    val headingWord: String

    /* the site publishes in English, so there is nothing to translate to */
    val english: Boolean get() = false

    /* The hosts this site serves, most canonical first.

       The browser's start screen lists them, so a newly supported site is
       there before it was ever visited. The list lives here because which hosts a site
       answers to is the site's own business. */
    val hosts: List<String>

    /* any address on those hosts, with or without the www */
    fun matches(url: String): Boolean =
        webRe.containsMatchIn(url) && WebAddress.site(url).let { h -> hosts.any { it.removePrefix("www.") == h } }

    /* One short line under the site's name on the browser's start screen,
       saying in the reader's words what they will find there. Required, and
       SiteContract checks it fits one line, so a newly added site cannot
       appear on that screen unexplained. */
    val blurb: String

    /* ---- urls ---- */

    /* any url of this site -> (the novel's listing base, its slug) */
    fun normalize(url: String): Pair<String, String>

    /* Asked even of a site whose list is one page; never fetched there. */
    fun listPageUrl(base: String, slug: String, page: Int): String = "$base?page=$page"

    /* The page holding the chapter list, when it is not the novel page.
       Null — most sites — means the novel page lists its own chapters.
       standardebooks.org's book page carries the title, author, cover and
       blurb and no chapters at all; the table of contents is a page of its
       own. gutenberg.org's chapters are in the book's read-online page.
       The novel page is still read for everything else. */
    fun listingUrl(base: String, slug: String): String? = null

    /* Strict: used for the WHOLE-DOCUMENT fallback, where a link's position
       vouches for nothing and the "latest chapters" widget looks the same as
       the real list. */
    fun isChapterPath(path: String, slug: String): Boolean

    /* Loose: used for links found INSIDE the chapter-list container. Sitting
       in the site's own list is the evidence that a link is a chapter, so this
       only has to keep the listing's own pagination out. It must NOT insist on
       a numbered url — a site is free to name chapters after their titles, and
       most of the novel would then be invisible. */
    fun isChapterInList(path: String, slug: String): Boolean = isChapterPath(path, slug)

    /* Asked of each link INSIDE the chapter-list container, before the url
       rules: is this link one of the listing's own entries? A url cannot
       always tell. americanliterature.com files a "PART I" section heading
       at a url shaped exactly like a chapter's, and its page has no text, so
       collected as a chapter it fails to save on every run — but the site
       marks the entry as a section in the markup itself. */
    fun inListing(a: Element): Boolean = true

    /* The chapter list, read by the site itself, for a site whose chapters
       are not links at all. Null — every site but one — means read the
       links in `listScope`. gutenberg.org serves a whole book as one page and
       marks its chapters only by their headings; each entry's url is that
       page plus a fragment naming the section (see chaptersShareAPage). */
    fun chapterList(doc: Document, slug: String): List<Listing.Link>? = null

    /* The chapters are sections of ONE page, told apart by their urls'
       fragments. The engine then fetches and parses that page once and asks
       `section` for each chapter's own HTML, rather than fetching — and
       parsing, twenty at a time — a whole book for every chapter. */
    val chaptersShareAPage: Boolean get() = false

    /* The HTML of the section `url`'s fragment names, cut out of `page`;
       null when the page has no such section. Only asked when
       chaptersShareAPage. */
    fun section(page: Document, url: String): String? = null

    /* the number the SITE prints for this chapter, if its url says. Null is a
       fine answer — the caller falls back to the chapter's position in the
       listing, which is the site's real answer anyway. */
    fun chapterNumFromUrl(url: String): Int?

    /* ---- a book served as one file ---- */

    /* The site hands out each book as a single ebook file rather than as
       chapter pages: the app saves that file the way it saves one added
       from the phone, and there is never a chapter list to check. Answered
       from the site alone, so a stored url can say it with no page. */
    val servesFiles: Boolean get() = false

    /* How to ask for the book's EPUB, read off its page. Null on a site
       that serves chapters, and on a page offering no EPUB. */
    fun bookFile(doc: Document): FileRequest? = null

    /* ---- the novel page ---- */

    /* container of the REAL chapter list. Pages also carry a "latest chapters"
       widget whose links must not pollute the chapter order. */
    val listScope: String

    /* Whether this site splits a chapter list over multiple pages at all.
       Almost every site does; vivutruyen2 is a short-story catalogue whose
       novels top out around eight chapters, all on the novel page. The
       corpus sweep uses this to know what shapes a site's fixtures OWE it:
       a paginating site must be captured with long, many-page novels among
       them, and a site that declares it never paginates must never show a
       fixture that does. */
    val paginates: Boolean get() = true

    /* Whether this site carries novels still being written. The serial
       sites all do; americanliterature.com is a library of published books,
       every one of them finished. The corpus sweep holds this both ways, as
       it does `paginates`: a site carrying unfinished work must have been
       captured with some among its pages, and a site that declares it
       carries none must never read a captured novel as unfinished. */
    val publishesUnfinished: Boolean get() = true

    /* The shortest time between two requests to this site, across the whole
       app (see Pace). The serial sites take twenty chapters at once; a site
       that answers a burst with "too many requests" names its pace here. */
    val requestGapMs: Long get() = 0L

    /* Where the browser's start screen opens this site. The front page, for
       a site that is all novels; a site that also carries other things
       opens on the part the app can download. */
    val startPath: String get() = "/"

    /* The listing runs NEWEST-FIRST on this site, so reading it in document
       order is reading the novel backwards. Positions name files, so this is
       not cosmetic: chapter 1 would be saved as the last file. Listing.collect
       flips a descending listing on the way in, so every consumer sees the
       same oldest-first order the other sites serve natively. */
    val listDescending: Boolean get() = false

    /* A paginating site has to say; SiteContract holds its answer to the
       captured pages. */
    fun maxPage(doc: Document, slug: String): Int = 1

    /* Every book of a site with nothing unfinished is complete; any other
       has to read its page. */
    fun isCompleted(doc: Document): Boolean = !publishesUnfinished

    fun title(doc: Document): String?

    /* Sites often append "- {author}" to the title. Folder names and the
       novels list carry the bare title; the author is stored separately. */
    fun bareTitle(doc: Document): String? = title(doc)?.let { Extractor.stripAuthor(it, author(doc)) }

    fun author(doc: Document): String?

    /* Alternative / other titles the site lists for this novel. Null when the
       page does not carry any — several hosts simply omit the field. */
    fun alternativeNames(doc: Document): String? = null

    /* Comma-separated genres / tags, as the site prints them. */
    fun genres(doc: Document): String? = null

    /* Origin / publisher / language line when the site has one ("Qidian
       International", "Chinese Novel", …). Not the host we scraped from. */
    fun source(doc: Document): String? = null

    /* The status string the site prints ("Completed", "Ongoing", "Full",
       "Đang ra", …). Distinct from isCompleted, which is the boolean the
       engine uses; this is what the novel-info screen shows. */
    fun statusLabel(doc: Document): String? = null

    /* Synopsis / description. Plain text, no site chrome. */
    fun description(doc: Document): String? = null

    /* The readers' rating the page prints, scaled to out of 10. Null when
       it prints none — and when nobody has voted: read-novel.com prints
       "nan" from 0 ratings and truyenfullmoi "0.0" from an empty count,
       neither of which is a score. The novel page shows it as the stars
       until the user rates the novel themselves. */
    fun rating(doc: Document): Double? = null

    /* ---- the chapter page ---- */

    /* The element holding the prose. Null lets the caller fall back to the
       largest div on the page, which is a guess and is treated as one. */
    fun chapterContent(doc: Document): Element?

    /* The chapter's own title element, for the heading line of the saved
       file. Null means take it from the link text instead. */
    fun chapterHeading(doc: Document): Element?
}

/* A POST of `form` to `url`, answered with the book file. */
data class FileRequest(val url: String, val form: Map<String, String>)

private val webRe = Regex("^\\s*https?://", RegexOption.IGNORE_CASE)

/* Shared helpers for the implementations. Not on the interface: a site is free
   to answer any of these differently, and several will. */
internal object SiteHelp {

    /* og:title first — it is the one field these sites fill consistently and
       it carries the bare title, where the h1 often carries site furniture. */
    fun metaTitle(doc: Document): String? =
        ogTitle(doc) ?: textOf(doc, "h3.title") ?: textOf(doc, "h1")

    fun ogTitle(doc: Document): String? =
        doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifEmpty { null }

    /* the words of the first element matching `selector`; null when there is
       no such element or it holds none */
    fun textOf(root: Element, selector: String): String? =
        root.selectFirst(selector)?.text()?.trim()?.ifEmpty { null }

    /* every one of `els` as one comma-separated line; null when none of them
       has any text */
    fun joined(els: Iterable<Element>): String? =
        els.map { it.text().trim() }.filter { it.isNotEmpty() }
            .distinct().joinToString(", ").ifEmpty { null }

    /* an element's words as one line, non-breaking spaces read as spaces */
    fun plainText(el: Element): String = el.text().replace('\u00a0', ' ').trim()

    /* A synopsis: its <p>s kept apart by a blank line, or the whole element
       as one line where it has none. */
    fun paragraphs(el: Element): String? =
        blocks(el.select("p")) ?: plainText(el).ifEmpty { null }

    fun blocks(els: Iterable<Element>): String? =
        els.map { plainText(it) }.filter { it.isNotEmpty() }
            .joinToString("\n\n").ifEmpty { null }

    /* Selector order: the first SELECTOR that matches anything wins. This is
       how the content container has always been chosen. */
    fun firstOf(doc: Document, selectors: List<String>): Element? {
        for (sel in selectors) doc.selectFirst(sel)?.let { return it }
        return null
    }

    /* Document order: the first ELEMENT matching any of them wins, which is
       what one comma-separated selectFirst does and what the chapter heading
       has always used. Every captured chapter page matches four of the five
       at once, so the two rules pick different elements and the distinction
       is load-bearing rather than academic. */
    fun anyOf(doc: Document, selectors: List<String>): Element? =
        doc.selectFirst(selectors.joinToString(", "))

    /* what follows "/<slug>/" in `path`; null when nothing does */
    fun under(path: String, slug: String): String? {
        val marker = "/$slug/"
        val i = path.indexOf(marker)
        return if (i < 0) null else path.substring(i + marker.length).ifEmpty { null }
    }

    /* highest N across every url on the page matching `re` */
    fun highestLink(doc: Document, re: Regex): Int {
        var max = 1
        for (a in doc.select("a[href]")) {
            val m = re.find(a.attr("href"))
            if (m != null) max = maxOf(max, m.groupValues[1].toInt())
        }
        return max
    }

    /* Text after an <h3>Label:</h3> inside the novel's .info block — the shape
       novelfull / truyenfull / truyenfullmoi all share. Labels are matched
       case-insensitively without a trailing colon. "N/A" is treated as empty
       (novelfull prints that for novels with no alternate title). */
    fun infoField(doc: Document, vararg labels: String): String? {
        return labelled(doc.select(".info h3"), *labels)
    }

    /* The value printed beside whichever of `labelEls` reads as one of
       `labels`: the links next to it, or failing any the rest of the words
       in the element that holds them both. */
    fun labelled(labelEls: Iterable<Element>, vararg labels: String): String? {
        fun key(s: String) = s.trim().trimEnd(':').lowercase()
        val want = labels.map { key(it) }.toSet()
        for (label in labelEls) {
            if (key(label.text()) !in want) continue
            val row = label.parent() ?: continue
            val v = joined(row.select("a")) ?: without(row, label.tagName()) ?: continue
            if (!v.equals("N/A", ignoreCase = true)) return v
        }
        return null
    }

    /* the words of `el` with every `tag` in it left out */
    fun without(el: Element, tag: String): String? =
        el.clone().also { it.select(tag).remove() }.text().trim().ifEmpty { null }

    /* value out of `best`, scaled to out of 10 — null for no votes or no score */
    fun scaledRating(value: String?, best: String?, votes: String?): Double? {
        val v = value?.trim()?.toDoubleOrNull() ?: return null
        val b = best?.trim()?.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
        val n = votes?.filter { it.isDigit() }?.toIntOrNull() ?: 0
        if (v.isNaN() || v <= 0 || n <= 0) return null
        return (v / b * 10).coerceIn(0.0, 10.0)
    }

    /* schema.org AggregateRating microdata, which truyenfull, truyenfullmoi
       and read-novel.com all print */
    fun schemaRating(doc: Document): Double? = scaledRating(
        doc.selectFirst("[itemprop=ratingValue]")?.text(),
        doc.selectFirst("[itemprop=bestRating]")?.text(),
        doc.selectFirst("[itemprop=ratingCount]")?.text(),
    )

    /* Synopsis containers these sites use. Prefer <p> breaks when present so
       a multi-paragraph blurb keeps its shape; otherwise collapse whitespace.
       Strips a leading "SUMMARY" label some hosts put inside the same element. */
    fun descriptionText(doc: Document): String? {
        val el = doc.selectFirst(".desc-text")
            ?: doc.selectFirst("h4.abstract + .txt .inner")
            ?: doc.selectFirst("h4.abstract + .txt")
            ?: return null
        return paragraphs(el)?.let { withoutSummaryLabel(it) }
    }

    fun withoutSummaryLabel(t: String): String? = t.removePrefix("SUMMARY").removePrefix("summary").trim().ifEmpty { null }

    /* ---- chapter headings ---- */

    /* "12", or "XII" in either case. Canonical numerals only, so
       "Chapter Did…" is a title and not 1001. */
    fun number(s: String): Int? = s.toIntOrNull() ?: roman(s.uppercase())

    private val romanRe = Regex("^M{0,3}(CM|CD|D?C{0,3})(XC|XL|L?X{0,3})(IX|IV|V?I{0,3})$")
    private val romanDigits = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)

    private fun roman(s: String): Int? {
        if (s.isEmpty() || !romanRe.matches(s)) return null
        val digits = s.map { romanDigits.getValue(it) }
        return digits.withIndex().sumOf { (i, d) -> if (d < (digits.getOrNull(i + 1) ?: 0)) -d else d }
    }

    /* the form Extractor.parseHeading reads */
    fun numberedHeading(n: Int, title: String): String =
        if (title.isEmpty()) "Chapter $n" else "Chapter $n: $title"

    /* the last number `re` captures in `url` */
    fun lastNumber(url: String, re: Regex): Int? =
        re.findAll(url).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

    /* the words the Vietnamese sites print for a finished novel */
    fun saysFinished(status: String): Boolean =
        status.trim().equals("Full", true) || status.contains("Hoàn", true)
}
