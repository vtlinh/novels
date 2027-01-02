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

    private fun removals(
        pictures: List<ChapterImage>,
        folders: Map<String, List<Saf.Entry>>,
        own: String?,
        asked: Set<String> = emptySet(),
    ) = ReadPictures.removals(
        pictures, asked, folders.mapKeys { "${it.key}/scenes" }, own?.let { "$it/scenes" },
    )

    @Test
    fun `only recorded pictures go`() {
        val files = listOf(file("p:N", "Chapter 1.png"), file("p:N", "holiday.png"))
        assertEquals(
            listOf(Removal("p:N/scenes/Chapter 1.png", "p:N/scenes/Chapter 1.png")),
            removals(listOf(picture(1, "p:N/scenes/Chapter 1.png")), mapOf("p:N" to files), own = "p:N"),
        )
    }

    /* THE DEFECT. With no folder on record, the sweep looked in one named
       after the slug, failed, and left the pictures on the phone. */
    @Test
    fun `without a folder on record the pictures are found where they were saved`() {
        val dir = "p:Novels/Library of Heaven's Path"
        val files = listOf(file(dir, "Chapter 1.png"))
        assertEquals("$dir/scenes", ChapterImages.picturesFolderOf(files[0].docId))
        assertEquals(
            listOf(Removal(files[0].docId, files[0].docId)),
            removals(listOf(picture(1, files[0].docId)), mapOf(dir to files), own = null),
        )
    }

    /* Two chapters can hold the same file once its copy was removed. */
    @Test
    fun `a file shared with a chapter asked for since stays for both`() {
        val files = listOf(file("p:N", "Chapter 1.png"))
        assertEquals(
            emptyList<Removal>(),
            removals(
                listOf(picture(1, files[0].docId), picture(2, files[0].docId)), mapOf("p:N" to files),
                own = "p:N", asked = setOf("Chapter 2.txt"),
            ),
        )
    }

    @Test
    fun `a picture asked for since stays`() {
        val files = listOf(file("p:N", "Chapter 1.png"), file("p:N", "Chapter 2.png"))
        val pictures = files.mapIndexed { i, f -> picture(i + 1, f.docId) }
        val asked = setOf("Chapter 2.txt")
        assertEquals(
            listOf(Removal(files[0].docId, files[0].docId)),
            removals(pictures, mapOf("p:N" to files), own = "p:N", asked = asked),
        )
        /* an old record that only shares its file name must not take it */
        val stale = picture(1, "p:Old/scenes/Chapter 2.png")
        for (kept in listOf(pictures[1], picture(2, "p:Older/scenes/Chapter 2.png"))) {
            assertEquals(
                listOf(Removal(stale.image, null)),
                removals(listOf(stale, kept), mapOf("p:N" to files), own = "p:N", asked = asked),
            )
        }
    }

    @Test
    fun `a file left in an old folder goes even if a kept picture shares its name`() {
        val old = file("p:Old", "Chapter 2.png")
        val kept = file("p:New", "Chapter 2.png")
        assertEquals(
            listOf(Removal(old.docId, old.docId)),
            removals(
                listOf(picture(1, old.docId), picture(2, kept.docId)),
                mapOf("p:Old" to listOf(old), "p:New" to listOf(kept)),
                own = "p:New", asked = setOf("Chapter 2.txt"),
            ),
        )
    }

    @Test
    fun `a renamed folder's pictures are still found`() {
        val files = listOf(file("p:New", "Chapter 1.png"))
        for (stored in listOf("p:Old/scenes/Chapter 1.png", "Chapter 1.png")) {
            assertEquals(
                listOf(Removal(stored, files[0].docId)),
                removals(listOf(picture(1, stored)), mapOf("p:New" to files), own = "p:New"),
            )
        }
    }

    @Test
    fun `a picture missing from a folder that was read is gone`() {
        val stored = "p:N/scenes/Chapter 1.png"
        for (own in listOf("p:N", null)) {
            assertEquals(
                listOf(Removal(stored, null)),
                removals(listOf(picture(1, stored)), mapOf("p:N" to emptyList()), own),
            )
        }
    }

    @Test
    fun `nothing is forgotten when its folder could not be read`() {
        val pictures = listOf(picture(1, "p:N/scenes/Chapter 1.png"), picture(2, "Chapter 2.png"))
        assertEquals(emptyList<Removal>(), removals(pictures, emptyMap(), own = null))
        assertEquals(emptyList<Removal>(), removals(pictures, emptyMap(), own = "p:N"))
        /* the old folder answers, but the novel's own one might hold it */
        assertEquals(emptyList<Removal>(), removals(pictures, mapOf("p:N" to emptyList()), own = "p:New"))
    }

    @Test
    fun `another novel's files are never taken by name`() {
        val files = listOf(file("p:Other", "Chapter 1.png"))
        assertEquals(
            emptyList<Removal>(),
            removals(
                listOf(picture(1, "p:N/scenes/Chapter 1.png"), picture(1, "Chapter 1.png")),
                mapOf("p:Other" to files), own = null,
            ),
        )
    }

    @Test
    fun `an erased novel added again starts with nothing asked for`() {
        assertTrue(ReadPictures.ASKED_PREFIX + "s" in NovelErase.prefKeys("s", emptySet()))
    }
}
