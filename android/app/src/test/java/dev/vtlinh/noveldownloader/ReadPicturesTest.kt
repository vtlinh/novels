package dev.vtlinh.noveldownloader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* Which novels lose their pictures. A wrong yes deletes files. */
class ReadPicturesTest {

    private val site = "https://novelfull.com/martial-peak.html"

    private fun due(
        read: Boolean = true,
        swept: Boolean = false,
        url: String = site,
        busy: Boolean = false,
    ) = ReadPictures.due(read, swept, url, busy)

    @Test
    fun `a novel marked as read loses its pictures once`() {
        assertTrue(due())
        assertTrue("a folder-scanned novel has no address", due(url = ""))
        assertFalse(due(read = false))
        assertFalse("a picture asked for later stays", due(swept = true))
    }

    @Test
    fun `a book that came as one file keeps its own illustrations`() {
        for (format in ImportedBook.Format.entries) {
            assertFalse(due(url = ImportedBook.urlFor(format)))
        }
        assertFalse(due(url = "https://bdebooks.com/en/books/the-blue-castle-by-l-m-montgomery/read/"))
    }

    @Test
    fun `a novel being downloaded waits`() {
        assertFalse(due(busy = true))
    }

    @Test
    fun `an erased novel added again starts unswept`() {
        assertTrue(ReadPictures.SWEPT_PREFIX + "s" in NovelErase.prefKeys("s"))
    }
}
