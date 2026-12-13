package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.LibraryRow.Tag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryRowTest {

    private val site = "https://truyenfull.today/some-novel/"
    private val imported = ImportedBook.urlFor(ImportedBook.Format.EPUB)

    private data class Case(
        val name: String,
        val want: Tag,
        val read: Boolean = false,
        val siteComplete: Boolean = false,
        val markedComplete: Boolean = false,
        val total: Int = -1,
        val local: Int = 0,
        val url: String = "",
        val active: Boolean = false,
        val queued: Boolean = false,
    ) {
        val complete get() = siteComplete || markedComplete
    }

    private fun tagOf(c: Case) = LibraryRow.tag(
        c.read, c.complete, c.markedComplete, c.total, c.local, c.url, c.active, c.queued,
    )

    private val cases = listOf(
        Case("finished, every chapter here", Tag.COMPLETE, siteComplete = true, total = 40, local = 40, url = site),
        Case("finished but chapters missing", Tag.DOWNLOAD, siteComplete = true, total = 40, local = 39, url = site),
        Case("finished with surplus chapters", Tag.DOWNLOAD, siteComplete = true, total = 40, local = 41, url = site),
        Case("ongoing with surplus chapters", Tag.DOWNLOAD, total = 40, local = 41, url = site),
        Case("hand-marked, no total, some local", Tag.COMPLETE, markedComplete = true, local = 5, url = site),
        Case("hand-marked, no total, nothing here", Tag.DOWNLOAD, markedComplete = true, local = 0, url = site),
        Case("hand-marked, counted, chapters missing", Tag.DOWNLOAD, markedComplete = true, total = 40, local = 10, url = site),
        Case("hand-marked, total zero, some local", Tag.COMPLETE, markedComplete = true, total = 0, local = 3),
        Case("ongoing, every chapter here", Tag.UP_TO_DATE, total = 40, local = 40, url = site),
        Case("ongoing, up to date, no url", Tag.UP_TO_DATE, total = 40, local = 40),
        Case("ongoing, chapters missing", Tag.DOWNLOAD, total = 40, local = 12, url = site),
        Case("never checked", Tag.DOWNLOAD, local = 12, url = site),
        Case("downloading", Tag.DOWNLOADING, total = 40, local = 12, url = site, active = true),
        Case("queued", Tag.QUEUED, total = 40, local = 12, url = site, queued = true),
        Case("active wins over queued", Tag.DOWNLOADING, url = site, active = true, queued = true),
        Case("no url, nothing to fetch from", Tag.NONE, total = 40, local = 12),
        Case("imported book", Tag.NONE, local = 12, url = imported),
        Case("imported book, busy", Tag.NONE, local = 12, url = imported, active = true, queued = true),
        Case("imported book, counted short", Tag.NONE, total = 40, local = 12, url = imported),
        Case("read wins over complete", Tag.READ, read = true, siteComplete = true, total = 40, local = 40, url = site),
        Case("read wins over up to date", Tag.READ, read = true, total = 40, local = 40, url = site),
        Case("read wins over downloading", Tag.READ, read = true, url = site, active = true),
        Case("read wins over a plain download", Tag.READ, read = true, local = 3, url = site),
    )

    @Test
    fun `tag follows the row rules`() {
        for (c in cases) assertEquals(c.name, c.want, tagOf(c))
    }

    @Test
    fun `settled agrees with tag for novels that are not hand-marked`() {
        for (c in cases.filter { !it.markedComplete && !it.read }) {
            val settled = LibraryRow.settled(c.complete, c.total, c.local)
            assertEquals(c.name, settled, tagOf(c) == Tag.COMPLETE)
        }
    }

    @Test
    fun `settled needs a counted total matched exactly`() {
        assertEquals(true, LibraryRow.settled(true, 10, 10))
        assertEquals(false, LibraryRow.settled(true, 10, 9))
        assertEquals(false, LibraryRow.settled(true, 10, 11))
        assertEquals(false, LibraryRow.settled(true, 0, 0))
        assertEquals(false, LibraryRow.settled(true, -1, 5))
        assertEquals(false, LibraryRow.settled(false, 10, 10))
    }

    @Test
    fun `count line`() {
        assertNull(LibraryRow.countLine(done = true, total = 40, local = 40, url = site))
        assertEquals("12/40 chapters", LibraryRow.countLine(false, 40, 12, site))
        assertEquals("12 chapter(s)", LibraryRow.countLine(false, -1, 12, site))
        assertEquals("12 chapter(s)", LibraryRow.countLine(false, 0, 12, site))
        assertEquals(
            "12 chapter(s) — tap Check status to locate",
            LibraryRow.countLine(false, -1, 12, ""),
        )
        assertEquals(
            "12/40 chapters — tap Check status to locate",
            LibraryRow.countLine(false, 40, 12, ""),
        )
    }
}
