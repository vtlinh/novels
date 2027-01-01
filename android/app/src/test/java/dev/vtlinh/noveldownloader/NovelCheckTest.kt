package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* Which addresses a status check may try for a novel. Recording one that
   belongs to another site re-downloads the whole novel from it. */
class NovelCheckTest {

    @Test
    fun `a novel from a site with one host is only checked there`() {
        val url = "https://truyenfullmoi.com/tien-nghich.1666/"
        assertEquals(listOf(url), NovelCheck.candidates(url, "tien-nghich"))
    }

    @Test
    fun `a truyenfull novel is checked on both truyenfull hosts`() {
        assertEquals(
            listOf("https://truyenfull.today/tien-nghich/", "https://truyenfull.live/tien-nghich/"),
            NovelCheck.candidates("https://truyenfull.today/tien-nghich/", "tien-nghich"),
        )
    }

    @Test
    fun `a novelfull novel is not checked on truyenfull`() {
        assertEquals(
            listOf("https://novelfull.net/martial-peak.html", "https://novelfull.com/martial-peak.html"),
            NovelCheck.candidates("https://novelfull.net/martial-peak.html", "martial-peak"),
        )
    }

    @Test
    fun `a book added from a file is not checked against a site`() {
        assertEquals(emptyList<String>(), NovelCheck.candidates("import:epub", "import-door"))
        assertEquals(emptyList<String>(), NovelCheck.candidates("import:pdf", "import-door"))
        assertEquals(emptyList<String>(), NovelCheck.candidates("import:kindle", "import-door"))
    }

    /* bdebooks.com serves each book as one EPUB, saved like a file added
       from the phone: there is no chapter list on the site to check. */
    @Test
    fun `a book downloaded as one file is not checked against a site`() {
        assertEquals(
            emptyList<String>(),
            NovelCheck.candidates("https://bdebooks.com/en/books/the-blue-castle/", "the-blue-castle"),
        )
    }

    @Test
    fun `a novel with no recorded address is tried everywhere`() {
        assertEquals(
            listOf(
                "https://truyenfull.today/tien-nghich/",
                "https://novelfull.com/tien-nghich.html",
                "https://truyenfull.live/tien-nghich/",
            ),
            NovelCheck.candidates("", "tien-nghich"),
        )
    }

    /* Opened in airplane mode, the app used to put off its next automatic
       check by the whole interval. */
    @Test
    fun `a check that reached no site is due again in an hour, not in days`() {
        val hour = 60L * 60 * 1000
        val now = 1_000 * 24 * hour
        for (days in 1..7) {
            val stamp = StatusAutoCheck.retryStamp(now, days)
            assertFalse(StatusAutoCheck.due(now + hour - 1, stamp, days))
            assertTrue(StatusAutoCheck.due(now + hour, stamp, days))
            assertFalse(StatusAutoCheck.due(now + hour, now, days))
            assertTrue(StatusAutoCheck.due(now + days * 24 * hour, now, days))
        }
        assertFalse(StatusAutoCheck.due(now, 0, 0))
        assertTrue(StatusAutoCheck.due(now, 0, 1))
    }

    @Test
    fun `only silence from every site counts as reaching none`() {
        fun nothing(vararg statuses: Int) = SiteHttp.Reach().apply { statuses.forEach(::note) }.nothing
        assertTrue(nothing(0, 0))
        assertFalse(nothing())
        assertFalse(nothing(0, 200, 0))
        assertFalse(nothing(0, 404))   // the novel is gone, the phone is online
    }
}
