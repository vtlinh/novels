package dev.vtlinh.noveldownloader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/* One reading of a novel's chapter list, page by page, for the download, the
   status check and the check that resumes where the last one ended.

   Everything destructive afterwards — which files are surplus, where each
   chapter belongs — takes this listing as the whole truth, so a page that
   would not load must never pass for a page that is not there. The rules for
   that are in Listing; this carries the state they judge. It was written out
   once per caller, and the copies drifted: a hole one of them had learned to
   see went on deleting chapters through another.

   `fetch` asks the site for a page: its HTML, or null, and the HTTP status.
   No network and no Android here, so ListingWalkTest can run it. */
internal class ListingWalk(
    private val site: Site,
    private val base: String,
    private val slug: String,
    /* the page already in hand: page 1, or null when reading resumes from a
       later page, which is fetched like the rest */
    firstDoc: Document?,
    /* the page reading starts at, and how many chapters come before it */
    private val firstPage: Int = 1,
    private val before: Int = 0,
    pageCount: Int = 1,
    private val fetch: suspend (List<Int>) -> List<Page>,
) {
    class Page(val html: String?, val status: Int)

    /* Discovery order IS the site's order, and the site's order names every
       file. Pages are therefore held as they land and collected in page
       order: adding a re-fetched page last would move its chapters to the end
       of the book. Only the links are kept, not the whole page. */
    private val pageFound = HashMap<Int, Listing.Found>()
    private val seen = LinkedHashMap<String, Listing.Link>()

    /* pages that would not load or held no chapters... */
    private val missed = LinkedHashSet<Int>()

    /* ...and of those, the ones the site said are not there. Only ever a
       404 or 410: it is what excuses a page as the count over-reading. */
    private val gone = HashSet<Int>()

    /* the highest page the pagination names; any page can raise it */
    var last = pageCount
        private set

    /* A page had no chapter-list container, so its links came from reading
       the whole document: a widget's, not the listing's. Nothing destructive
       may follow. */
    var fellBack = false
        private set

    /* Where the listing ends, for the next check to start from — see Resume:
       the page that held the last chapters, and how many came before it. */
    var lastChapterPage = firstPage
        private set
    var chaptersBeforePage = before
        private set

    init {
        if (firstDoc != null) {
            add(firstPage, Listing.collect(firstDoc, site, slug))
            last = maxOf(last, site.maxPage(firstDoc, slug))
        }
    }

    private var fetched = if (firstDoc != null) firstPage else firstPage - 1
    private val startsAt = fetched + 1

    val links: List<Listing.Link> get() = seen.values.toList()
    val missing: List<Int> get() = missed.toList()
    val complete: Boolean get() = missed.isEmpty()
    val firstGap: Int get() = Listing.firstGap(missed, last)

    private fun add(page: Int, found: Listing.Found): Boolean {
        if (found.fellBack) fellBack = true
        val ahead = seen.size
        for (link in found.links) seen.putIfAbsent(link.url, link)
        if (found.links.isEmpty()) return false
        lastChapterPage = page
        chaptersBeforePage = before + ahead
        return true
    }

    /* Every page up to the last, a later one raising the count included. */
    suspend fun readAll(goOn: () -> Boolean = { true }, onBatch: (List<Int>) -> Unit = {}) {
        while (fetched < last && goOn()) {
            val batch = ((fetched + 1)..last).toList()
            onBatch(batch)
            missed.addAll(batch)
            ask(batch)
            fetched = batch.last()
        }
        accountForRange()
    }

    /* Ask for `pages` and file each answer. See Listing.record for
       `mayMarkMissing`. */
    suspend fun ask(pages: List<Int>, mayMarkMissing: Boolean = true) {
        for ((p, page) in pages.zip(fetch(pages))) {
            if (!Listing.record(p, Listing.answer(page.html, page.status), gone, missed, mayMarkMissing)) continue
            val d = Jsoup.parse(page.html!!, base)
            pageFound[p] = Listing.collect(d, site, slug)
            last = maxOf(last, site.maxPage(d, slug))
        }
        accountForRange()
    }

    /* Every page in range is either read or recorded as missing. A count
       raised by a page asked for again leaves pages never requested at all,
       and those must not be skipped in silence: the listing then read as
       complete with a page of chapters absent, and the dedupe deleted them. */
    private fun accountForRange() {
        for (p in startsAt..last) if (p !in pageFound) missed.add(p)
    }

    /* The missing pages past the end of what loaded, which the site says are
       not there: the count over-reading, unless asking once more finds them. */
    val tailSuspects: List<Int>
        get() {
            val lastReal = pageFound.keys.maxOrNull() ?: 1
            return missed.filter { it in gone && it > lastReal }
        }

    /* Write off the page count's over-read — see Listing.forgivableTailPages.
       When nothing could be written off, returns how many pages the site says
       are not there and which stay holes; otherwise 0. */
    fun forgiveOverRead(): Int {
        val forgivable = Listing.forgivableTailPages(missed, gone, pageFound.keys, last)
        missed.removeAll(forgivable.toSet())
        return if (forgivable.isEmpty()) missed.count { it in gone } else 0
    }

    /* Take the chapters of every page before the first hole, in page order.
       Those are still at the positions they belong to; anything past the hole
       would be named after its neighbour.

       A page can fail without failing — a 200 carrying a "not found" body, a
       WAF interstitial, a layout the selectors no longer match — so a page
       with no chapters on it was not read, whatever it answered, and is a
       hole like any other. NOT `gone`: it answered, so it exists, and calling
       it missing excused it exactly when it was the last page, fifty chapters
       of a throttled listing with it. Returns that page, or null. */
    fun collect(): Int? {
        for (p in startsAt until firstGap) {
            val found = pageFound[p] ?: continue
            if (add(p, found)) continue
            pageFound.remove(p)
            missed.add(p)
            return p
        }
        return null
    }
}
