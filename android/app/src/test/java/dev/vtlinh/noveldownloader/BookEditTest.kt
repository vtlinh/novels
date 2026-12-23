package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* Which books the reader may edit, what a typed title becomes, and how a
   picked cover is sized. */
class BookEditTest {

    @Test
    fun onlyABookAddedFromThePhoneIsEditable() {
        for (format in ImportedBook.Format.entries) {
            assertTrue(ImportedBook.addedFromPhone(ImportedBook.urlFor(format)))
        }
        assertFalse(ImportedBook.addedFromPhone(""))
        assertFalse(ImportedBook.addedFromPhone("https://novelfull.com/dune.html"))
        /* saved from a file too, but the site has its details */
        val site = Sites.all.first { it.servesFiles }
        val url = "https://${site.hosts.first()}/dune"
        assertFalse(ImportedBook.addedFromPhone(url))
    }

    @Test
    fun titleIsOneLineWithoutItsAuthor() {
        assertEquals("Dune", ImportedBook.shownTitle("  Dune \n", ""))
        assertEquals("Dune Messiah", ImportedBook.shownTitle("Dune\n  Messiah", ""))
        assertEquals("Dune", ImportedBook.shownTitle("Dune - Frank Herbert", "Frank Herbert"))
        assertEquals("Dune - Frank Herbert", ImportedBook.shownTitle("Dune - Frank Herbert", ""))
        assertEquals("", ImportedBook.shownTitle(" \n ", "Frank Herbert"))
    }

    @Test
    fun authorIsOneLineAndMayBeBlank() {
        assertEquals("Frank Herbert", ImportedBook.cleanAuthor("  Frank\n Herbert "))
        assertEquals("", ImportedBook.cleanAuthor(" \n "))
    }

    @Test
    fun coverShrinksToFitAndNeverGrows() {
        assertEquals(900 to 1200, Covers.fitInside(3000, 4000, 1200))
        assertEquals(1200 to 900, Covers.fitInside(4000, 3000, 1200))
        assertEquals(300 to 400, Covers.fitInside(300, 400, 1200))
        assertEquals(1 to 1200, Covers.fitInside(1, 9000, 1200))
    }
}
