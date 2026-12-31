package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.ReadPictures.Removal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* Which novels lose their pictures, and which files go. A wrong yes
   deletes files. */
class ReadPicturesTest {

    private val site = "https://novelfull.com/martial-peak.html"

    private fun due(read: Boolean = true, url: String = site, busy: Boolean = false) =
        ReadPictures.due(read, url, busy)

    @Test
    fun `a novel marked as read loses its pictures`() {
        assertTrue(due())
        assertTrue("a folder-scanned novel has no address", due(url = ""))
        assertFalse(due(read = false))
    }

    @Test
    fun `a book that came as one file keeps its own illustrations`() {
        for (format in ImportedBook.Format.entries) {
            assertFalse(due(url = ImportedBook.urlFor(format)))
        }
        assertFalse(due(url = "https://bdebooks.com/en/books/the-blue-castle-by-l-m-montgomery/read/"))
        assertFalse("a site the app dropped may have served files", due(url = "https://gone.example/book"))
    }

    @Test
    fun `a novel being downloaded waits`() {
        assertFalse(due(busy = true))
    }

    private fun file(dir: String, name: String) = Saf.Entry("$dir/scenes/$name", name, isDir = false)

    private fun picture(chapter: Int, image: String) = ChapterImage("Chapter $chapter.txt", image)

    @Test
    fun `only recorded pictures go`() {
        val files = listOf(file("p:N", "Chapter 1.png"), file("p:N", "holiday.png"))
        assertEquals(
            listOf(Removal("p:N/scenes/Chapter 1.png", "p:N/scenes/Chapter 1.png")),
            ReadPictures.removals(
                listOf(picture(1, "p:N/scenes/Chapter 1.png")), emptySet(), files, ownFolder = true,
            ),
        )
    }

    @Test
    fun `a picture asked for since stays`() {
        val files = listOf(file("p:N", "Chapter 1.png"), file("p:N", "Chapter 2.png"))
        val pictures = files.mapIndexed { i, f -> picture(i + 1, f.docId) }
        assertEquals(
            listOf(Removal(files[0].docId, files[0].docId)),
            ReadPictures.removals(pictures, setOf("Chapter 2.txt"), files, ownFolder = true),
        )
        /* an old record that only shares its file name must not take it */
        val stale = picture(1, "p:Old/scenes/Chapter 2.png")
        assertEquals(
            listOf(Removal(stale.image, null)),
            ReadPictures.removals(
                listOf(stale, pictures[1]), setOf("Chapter 2.txt"), files, ownFolder = true,
            ),
        )
    }

    @Test
    fun `an asked picture on an old record is not taken by its name`() {
        val files = listOf(file("p:New", "Chapter 2.png"))
        val pictures = listOf(
            picture(1, "p:Older/scenes/Chapter 2.png"),
            picture(2, "p:Old/scenes/Chapter 2.png"),
        )
        assertEquals(
            listOf(Removal(pictures[0].image, null)),
            ReadPictures.removals(pictures, setOf("Chapter 2.txt"), files, ownFolder = true),
        )
    }

    @Test
    fun `an empty listing forgets nothing`() {
        assertEquals(
            emptyList<Removal>(),
            ReadPictures.removals(
                listOf(picture(1, "p:N/scenes/Chapter 1.png")), emptySet(), emptyList(), ownFolder = true,
            ),
        )
    }

    @Test
    fun `a renamed folder's pictures are still found`() {
        val files = listOf(file("p:New", "Chapter 1.png"))
        val old = "p:Old/scenes/Chapter 1.png"
        for (stored in listOf(old, "Chapter 1.png")) {
            assertEquals(
                listOf(Removal(stored, files[0].docId)),
                ReadPictures.removals(listOf(picture(1, stored)), emptySet(), files, ownFolder = true),
            )
        }
    }

    @Test
    fun `a guessed folder never gives up another novel's files`() {
        val files = listOf(file("p:Other", "Chapter 1.png"))
        assertEquals(
            emptyList<Removal>(),
            ReadPictures.removals(
                listOf(picture(1, "p:N/scenes/Chapter 1.png"), picture(1, "Chapter 1.png")),
                emptySet(), files, ownFolder = false,
            ),
        )
        assertEquals(
            listOf(Removal(files[0].docId, files[0].docId)),
            ReadPictures.removals(listOf(picture(1, files[0].docId)), emptySet(), files, ownFolder = false),
        )
    }

    @Test
    fun `an erased novel added again starts with nothing asked for`() {
        assertTrue(ReadPictures.ASKED_PREFIX + "s" in NovelErase.prefKeys("s"))
    }
}
