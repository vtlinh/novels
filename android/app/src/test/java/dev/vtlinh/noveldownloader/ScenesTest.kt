package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* Slack filename is the content hash. */
class ScenesTest {

    @Test
    fun `chapter files drop the txt suffix`() {
        assertEquals("Chapter 12", Scenes.chapterStem("Chapter 12.txt"))
        assertEquals("Chapter 12", Scenes.chapterStem("Chapter 12.txt.gz"))
    }

    @Test
    fun `scene files are pictures or json, not chapters`() {
        assertTrue(Scenes.isSceneFile("Chapter 1.json"))
        assertTrue(Scenes.isSceneFile("Chapter 1.png"))
        assertFalse(Scenes.isSceneFile("Chapter 1.txt"))
        assertFalse(Scenes.isSceneFile("notes.txt"))
    }

    @Test
    fun `Slack filename is SHA-256 of the chapter bytes and nothing else`() {
        /* SHA-256("abc") — known vector, proves the digest is not salted. */
        val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(abc, Scenes.contentHash("abc"))
        assertEquals("$abc.txt", Scenes.slackFileName("abc"))
        assertEquals(Scenes.contentHash("abc"), Scenes.contentHash("abc"))
        assertTrue(Scenes.contentHash("abc") != Scenes.contentHash("abc\n"))
        assertEquals(64, Scenes.contentHash("any chapter text").length)
        assertFalse(Scenes.slackFileName("abc").contains("scene"))
        assertFalse(Scenes.slackFileName("abc").startsWith("scene-"))
    }

    @Test
    fun `chapter number is read from the Chapter N name`() {
        assertEquals("Chapter 12", Scenes.chapterStem("Chapter 12.png"))
        assertEquals(12, Scenes.chapterNumber("Chapter 12.png"))
        assertEquals(374, Scenes.chapterNumber("Chapter 374.jpg"))
        assertEquals(1, Scenes.chapterNumber("Chapter 1.txt.gz"))
        assertEquals(21, Scenes.chapterNumber("Chapter 21.txt"))
        assertTrue((Scenes.chapterNumber("Chapter 2.png") ?: 0) < (Scenes.chapterNumber("Chapter 10.png") ?: 0))
    }

    /* After an inserted chapter shifted Chapter 5 to 6, its picture is
       still scenes/Chapter 5.png. The new Chapter 5's picture must not
       overwrite it. */
    @Test
    fun `a picture name another chapter still owns is not reused`() {
        val owned = setOf("Chapter 5.webp", "Chapter 5 (2).webp")
        assertEquals("Chapter 5 (3).webp", Scenes.freeImageName("Chapter 5.txt", ".webp") { it in owned })
        assertEquals("Chapter 5.webp", Scenes.freeImageName("Chapter 5.txt", ".webp") { false })
    }

    /* The second picture of a book's chapter, made smaller, keeps its
       number and does not take the first one's name. */
    @Test
    fun `a smaller copy is named after the file it replaces`() {
        assertEquals("Chapter 5 (2).webp", Scenes.freeImageName("Chapter 5 (2).png", ".webp") { it == "Chapter 5.webp" })
        assertEquals("Chapter 5 (2).webp", Scenes.freeImageName("Chapter 5.png", ".webp") { it == "Chapter 5.webp" })
    }

    /* Linh's folder: 6880 was there twice, 6860 once. */
    @Test
    fun `files that go by one chapter's name are found, the plain name first`() {
        assertEquals(
            listOf(listOf("Chapter 6880.webp", "Chapter 6880 (2).webp", "Chapter 6880 (10).webp")),
            Scenes.sharingAName(
                listOf("Chapter 6860.webp", "Chapter 6880 (10).webp", "Chapter 6880 (2).webp", "Chapter 6880.webp", "Chapter 688.webp"),
            ),
        )
        assertEquals(
            listOf(listOf("Chapter 1 - Contents.webp", "Chapter 1 - Contents (2).png")),
            Scenes.sharingAName(listOf("Chapter 1 - Contents (2).png", "Chapter 1 - Contents.webp", "Chapter 2 - Contents.webp")),
        )
    }

    @Test
    fun `files the app did not name are never taken for copies`() {
        assertEquals(
            emptyList<List<String>>(),
            Scenes.sharingAName(
                listOf("holiday.png", "holiday (2).png", "part~Chapter 1.webp", "Chapter 1.webp", "Chapter 1 (2).txt", ".nomedia"),
            ),
        )
    }
}
