package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.sites.Truyenfull
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/* Reading a chapter list across its pages, with pages that fail on the way.

   Whatever this calls complete is what the dedupe deletes files against, so
   each case is about which pages may be missing without anyone noticing.

   The pages are the captured ones of a 140-page novel: page 1, page 2 and the
   last. A site this size cannot be captured whole, so the pages in between
   are page 2 with its chapter numbers moved on, and the page count is cut
   down to the few a test needs. */
class ListingWalkTest {

    private val base = "https://truyenfull.today/de-ba/"
    private val page1 = Manifests.page("truyenfull/de-ba.html")
    private val page2 = Manifests.page("truyenfull/listing-de-ba-page-2.html")

    private val pageLink = Regex("trang-(\\d+)")

    private val statedCount = Regex("(id=\"total-page\"[^>]*value=\")\\d+")

    /* the pages say their count twice: in the links and in a hidden field */
    private fun counted(html: String, pages: Int) =
        statedCount.replace(
            pageLink.replace(html) { "trang-${minOf(it.groupValues[1].toInt(), pages)}" },
        ) { "${it.groupValues[1]}$pages" }

    private fun page(p: Int, pages: Int): String {
        val html = if (p == 1) page1 else Regex("chuong-(\\d+)").replace(page2) {
            "chuong-${it.groupValues[1].toInt() + (p - 2) * 1000}"
        }
        return counted(html, pages)
    }

    private val notThere = SiteHttp.Answer<String>(null, 404)
    private val timedOut = SiteHttp.Answer<String>(null, 0)
    private val blank = SiteHttp.Answer("<html><body></body></html>", 200)

    /* `answers` is what the site says instead of serving a page, one answer
       per time it is asked; after those it serves it. */
    private fun walk(
        pages: Int,
        answers: Map<Int, List<SiteHttp.Answer<String>>> = emptyMap(),
        from: Int = 1,
        before: Int = 0,
        countOf: (Int) -> Int = { pages },
        asked: MutableList<Int> = ArrayList(),
    ): ListingWalk {
        val left = answers.mapValues { ArrayDeque(it.value) }
        return ListingWalk(
            Truyenfull, base, "de-ba",
            firstDoc = if (from == 1) Jsoup.parse(page(1, countOf(1)), base) else null,
            firstPage = from,
            before = before,
            pageCount = if (from == 1) 1 else pages,
        ) { ps ->
            asked.addAll(ps)
            ps.map { p -> left[p]?.removeFirstOrNull() ?: SiteHttp.Answer(page(p, countOf(p)), 200) }
        }
    }

    private fun always(p: SiteHttp.Answer<String>) = List(10) { p }

    @Test
    fun `pages are read in order and the end is where the last chapters were`() = runBlocking {
        val w = walk(4)
        w.readAll()
        assertNull(w.collect())
        assertTrue(w.complete)
        assertEquals(200, w.links.size)
        assertTrue(w.links.first().url.endsWith("/de-ba/chuong-1/"))
        assertEquals(4, w.lastChapterPage)
        assertEquals(150, w.chaptersBeforePage)
    }

    @Test
    fun `a page asked for again still lands in its own place`() = runBlocking {
        val whole = walk(4).also { it.readAll(); it.collect() }
        val w = walk(4, mapOf(2 to listOf(timedOut)))
        w.readAll()
        assertEquals(listOf(2), w.missing)
        w.ask(w.missing)
        w.collect()
        assertTrue(w.complete)
        assertEquals(whole.links, w.links)
    }

    @Test
    fun `a hole keeps only the chapters before it`() = runBlocking {
        val w = walk(4, mapOf(3 to always(timedOut)))
        w.readAll()
        w.forgiveOverRead()
        w.collect()
        assertFalse(w.complete)
        assertEquals(3, w.firstGap)
        assertEquals(100, w.links.size)
        assertEquals(2, w.lastChapterPage)
    }

    /* the one shape a pagination over-read takes */
    @Test
    fun `a single trailing 404 is the over-read and is forgiven`() = runBlocking {
        val w = walk(4, mapOf(4 to always(notThere)))
        w.readAll()
        assertEquals(listOf(4), w.tailSuspects)
        w.ask(w.tailSuspects)
        assertEquals(0, w.forgiveOverRead())
        w.collect()
        assertTrue(w.complete)
        assertEquals(150, w.links.size)
    }

    @Test
    fun `two trailing 404s are a gap, not a miscount`() = runBlocking {
        val w = walk(4, mapOf(3 to always(notThere), 4 to always(notThere)))
        w.readAll()
        assertEquals(2, w.forgiveOverRead())
        w.collect()
        assertFalse(w.complete)
    }

    @Test
    fun `a 404 inside the book is never forgiven`() = runBlocking {
        val w = walk(4, mapOf(3 to always(notThere)))
        w.readAll()
        assertEquals(emptyList<Int>(), w.tailSuspects)
        w.forgiveOverRead()
        assertEquals(listOf(3), w.missing)
    }

    /* A throttle page answers 200 with no chapter list. Written off, it took
       the end of the novel with it. */
    @Test
    fun `a blank last page is a gap`() = runBlocking {
        val w = walk(4, mapOf(4 to always(blank)))
        w.readAll()
        w.forgiveOverRead()
        assertTrue(w.complete)
        assertEquals(4, w.collect())
        w.forgiveOverRead()
        assertFalse(w.complete)
        assertEquals(150, w.links.size)
    }

    /* a 404 that a later timeout contradicts is no longer evidence */
    @Test
    fun `a page that stops answering is not forgiven for having said 404 once`() = runBlocking {
        val w = walk(4, mapOf(4 to listOf(notThere, timedOut)))
        w.readAll()
        w.ask(w.tailSuspects)
        w.forgiveOverRead()
        assertFalse(w.complete)
    }

    /* the status check never downloads, so nothing would put them back */
    @Test
    fun `a check does not take a first 404 as proof`() = runBlocking {
        val w = walk(4, mapOf(4 to listOf(timedOut, notThere)))
        w.readAll()
        w.ask(w.missing, mayMarkMissing = false)
        w.forgiveOverRead()
        assertFalse(w.complete)
    }

    @Test
    fun `a page that raises the count on a retry leaves no page unasked for`() = runBlocking {
        val w = walk(6, mapOf(4 to listOf(timedOut)), countOf = { if (it == 4) 6 else 4 })
        w.readAll()
        assertEquals(4, w.last)
        w.ask(w.missing)
        assertEquals(6, w.last)
        assertEquals(listOf(5, 6), w.missing)
        w.collect()
        assertFalse(w.complete)
    }

    @Test
    fun `Stop leaves the rest of the list missing`() = runBlocking {
        val w = walk(4)
        w.readAll({ false })
        assertEquals(listOf(2, 3, 4), w.missing)
    }

    @Test
    fun `reading from a later page counts the chapters before it`() = runBlocking {
        val asked = ArrayList<Int>()
        val w = walk(4, from = 3, before = 100, asked = asked)
        w.readAll()
        w.forgiveOverRead()
        w.collect()
        assertTrue(w.complete)
        assertEquals(listOf(3, 4), asked)
        assertEquals(100, w.links.size)
        assertEquals(4, w.lastChapterPage)
        assertEquals(150, w.chaptersBeforePage)
    }

    @Test
    fun `a resumed read whose first page is not there is not complete`() = runBlocking {
        val w = walk(4, mapOf(3 to always(notThere), 4 to always(notThere)), from = 3, before = 100)
        w.readAll()
        w.forgiveOverRead()
        w.collect()
        assertFalse(w.complete)
    }
}
