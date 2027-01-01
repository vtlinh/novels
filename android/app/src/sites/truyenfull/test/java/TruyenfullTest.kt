package dev.vtlinh.noveldownloader.sites

import dev.vtlinh.noveldownloader.SiteContract
import dev.vtlinh.noveldownloader.SiteCover
import dev.vtlinh.noveldownloader.Sites
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TruyenfullTest : SiteContract() {
    override val site = Sites.all.first { it.name == "truyenfull" }

    /* Vietnamese source, so a downloaded novel is worth translating. */
    @Test
    fun `it is not an English site`() {
        assertFalse(site.english)
        assertEquals("Chương", site.headingWord)
    }

    @Test
    fun `both hosts are recognised`() {
        assertTrue(site.matches("https://truyenfull.today/tu-tien/"))
        assertTrue(site.matches("https://truyenfull.live/tu-tien/"))
        assertEquals("tu-tien", site.normalize("https://truyenfull.live/tu-tien/chuong-5/").second)
    }

    /* The site's image server refuses a request that does not name the site
       it came from (measured 2026-12-28: 403 without, the picture with). The
       address for link previews can serve an empty file while the picture the
       page shows works (12 of 12 novels on 2027-01-01), so both are offered. */
    @Test
    fun `every page offers the cover it shows, asked for in the site's name`() {
        for (r in novels) {
            val doc = Jsoup.parse(page(r[1]), r[3])
            val link = SiteCover.link(doc)
            assertTrue("${r[1]}: $link", link != null && link.urls.all { it.startsWith("https://") })
            assertTrue("${r[1]}: $link", doc.selectFirst(".book img")!!.absUrl("src") in link!!.urls)
            assertEquals(r[1], "https://${java.net.URI(r[3]).host}/", link.referer)
        }
    }

    /* Later list pages raise the count too: page 4 of this 23-page novel
       links page 24, which is a 404. */
    @Test
    fun `a list page does not count links past the last page`() {
        for (file in listOf("page-4", "page-23-last")) {
            val doc = Jsoup.parse(page("truyenfull/listing-ga-cho-thu-sinh-benh-tat-$file.html"))
            assertEquals(file, 23, site.maxPage(doc, "ga-cho-thu-sinh-benh-tat"))
        }
    }

    /* A count that is behind would end the list early, and the chapters after
       it would pass for ones the site dropped. */
    @Test
    fun `a stated count that is behind still leads to the next page`() {
        val doc = Jsoup.parse(page("truyenfull/listing-ga-cho-thu-sinh-benh-tat-page-4.html"))
        doc.selectFirst("input#total-page")!!.attr("value", "4")
        doc.select("a[href*=/trang-23/]").remove()
        assertEquals(5, site.maxPage(doc, "ga-cho-thu-sinh-benh-tat"))
    }
}
