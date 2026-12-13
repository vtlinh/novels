package dev.vtlinh.noveldownloader.sites

import dev.vtlinh.noveldownloader.FileRequest
import dev.vtlinh.noveldownloader.ImportedBook
import dev.vtlinh.noveldownloader.SiteContract
import dev.vtlinh.noveldownloader.Sites
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BdebooksTest : SiteContract() {
    override val site = Sites.all.first { it.name == "bdebooks" }

    private val blueCastle = "https://bdebooks.com/en/books/the-blue-castle-by-l-m-montgomery/"

    private fun doc(slug: String) =
        Jsoup.parse(page("bdebooks/$slug.html"), "https://bdebooks.com/en/books/$slug/")

    private fun epub(slug: String) =
        javaClass.getResourceAsStream("/pages/bdebooks/$slug.epub")!!.use { it.readBytes() }

    @Test
    fun `it is an English site that serves whole books`() {
        assertTrue(site.english)
        assertTrue(site.servesFiles)
        assertFalse(site.publishesUnfinished)
    }

    @Test
    fun `the browser opens the site on its English ebooks`() {
        assertEquals("/en/ebooks/", site.startPath)
        assertTrue(site.matches("https://bdebooks.com${site.startPath}"))
        assertFalse(site.matches("https://bdebooks.com.evil.com/en/books/x/"))
        assertFalse(site.matches("https://standardebooks.org/ebooks"))
    }

    /* The book page, its reader and a www. spelling all name one book. */
    @Test
    fun `every page of a book normalises to the bare book url`() {
        for (u in listOf(
            blueCastle,
            "https://bdebooks.com/en/books/the-blue-castle-by-l-m-montgomery",
            "https://bdebooks.com/en/books/the-blue-castle-by-l-m-montgomery/read/",
            "https://www.bdebooks.com/en/books/the-blue-castle-by-l-m-montgomery/#download",
        )) {
            assertEquals(u, Pair(blueCastle, "the-blue-castle-by-l-m-montgomery"), site.normalize(u))
        }
    }

    @Test
    fun `a page that is not an English book names no novel`() {
        for (u in listOf(
            "https://bdebooks.com/",
            "https://bdebooks.com/en/ebooks/",
            "https://bdebooks.com/en/ebook-directory/page/2/",
            "https://bdebooks.com/en/books/popular/",
            "https://bdebooks.com/en/books/recently-added/?page=2",
            "https://bdebooks.com/en/books/featured/",
            "https://bdebooks.com/en/authors/lucy-maud-montgomery/",
            "https://bdebooks.com/vi/",
        )) {
            assertEquals(u, "", site.normalize(u).second)
        }
    }

    @Test
    fun `the EPUB is asked for by posting its button back to the book page`() {
        assertEquals(
            FileRequest(blueCastle, mapOf("go" to "download.127984")),
            site.bookFile(doc("the-blue-castle-by-l-m-montgomery")),
        )
    }

    /* The PDF and MOBI forms sit beside the EPUB's; only the EPUB is taken. */
    @Test
    fun `a page offering no EPUB asks for nothing`() {
        val d = doc("beyond-good-and-evil-by-friedrich-nietzsche")
        assertTrue(d.select("form[data-bde-format]").size >= 3)
        d.select("form[data-bde-format=epub]").remove()
        assertNull(site.bookFile(d))
    }

    @Test
    fun `the page's book data is read`() {
        val d = doc("the-blue-castle-by-l-m-montgomery")
        assertEquals("The Blue Castle", site.title(d))
        assertEquals("Lucy Maud Montgomery", site.author(d))
        assertEquals("Contemporary Literary, Contemporary Romance, Domestic Fiction, Young Adult", site.genres(d))
        assertTrue(site.description(d)!!.startsWith("At twenty-nine, Valancy Stirling"))
        assertNull("no one has rated it", site.rating(d))
    }

    @Test
    fun `a book with several authors names them all`() {
        assertEquals("Ben Hopkin, Carolyn McCray", site.author(doc("moonrush-ben-hopkin")))
    }

    /* "No author is recorded for this book" is the site saying so, not a name. */
    @Test
    fun `a magazine issue has no author`() {
        assertNull(site.author(doc("harpers-young-people-february-15-1881")))
    }

    /* The JSON-LD description is the site's own advertising line ("Read X by
       Y online or download it free…") and must never pass as a blurb. */
    @Test
    fun `the site's advertising line is never read as a description`() {
        for (r in novels) {
            val desc = site.description(Jsoup.parse(page(r[1]), r[3])) ?: continue
            assertFalse("${r[1]}: $desc", desc.contains("download it free"))
        }
        assertNull(site.description(doc("a-fathers-claim-kim-cates")))
    }

    /* The captured EPUB is the site's real file for The Blue Castle, a
       public-domain book. The app reads it like a file added from the
       phone, and the page's book data wins over the file's. */
    @Test
    fun `the site's EPUB is read, and the page's book data is put on it`() {
        val d = doc("the-blue-castle-by-l-m-montgomery")
        val file = ImportedBook.read("the-blue-castle-by-l-m-montgomery.epub", epub("the-blue-castle-by-l-m-montgomery"))
        assertEquals(ImportedBook.Format.EPUB, file.format)
        assertTrue("${file.chapters.size} chapters", file.chapters.size > 30)
        val book = ImportedBook.withSiteData(file, site.title(d), site.author(d), site.description(d))
        assertEquals("The Blue Castle", book.title)
        assertEquals("Lucy Maud Montgomery", book.author)
        assertEquals(site.description(d), book.description)
        assertEquals(file.chapters, book.chapters)
    }

    @Test
    fun `a page with no blurb keeps the file's`() {
        val file = ImportedBook.read("the-blue-castle-by-l-m-montgomery.epub", epub("the-blue-castle-by-l-m-montgomery"))
        val withFiles = file.copy(description = "From the file.")
        val book = ImportedBook.withSiteData(withFiles, "The Blue Castle", null, null)
        assertEquals("From the file.", book.description)
        assertEquals(file.author, book.author)
    }

    /* Nothing may check, rename or tidy a book saved from one file. */
    @Test
    fun `a downloaded book is never checked against the site`() {
        assertTrue(ImportedBook.fromFile(blueCastle))
        assertTrue(ImportedBook.fromFile("https://bdebooks.com/en/books/the-blue-castle-by-l-m-montgomery/read/"))
        assertFalse(ImportedBook.fromFile("https://novelfull.com/martial-peak.html"))
    }
}
