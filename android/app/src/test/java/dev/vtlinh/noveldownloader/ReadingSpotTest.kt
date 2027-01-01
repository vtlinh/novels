package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingSpotTest {

    @Test
    fun `a saved spot reads back as it was written`() {
        val s = ReadingSpot.encode("Chapter 51.txt", 4)
        assertEquals("Chapter 51.txt|4", s)
        assertEquals(Pair("Chapter 51.txt", 4), ReadingSpot.parse(s))
    }

    /* The first '|' is the separator, as it always was at every reader.
       Chapter file names never hold one (Extractor.sanitize turns it into
       '-'), so this case is not round-tripped, only pinned. */
    @Test
    fun `a name holding a bar splits at the first bar`() {
        assertEquals(Pair("A", 0), ReadingSpot.parse(ReadingSpot.encode("A|B.txt", 3)))
        assertEquals(Pair("A", 3), ReadingSpot.parse("A|3"))
    }

    @Test
    fun `a save is skipped only when the spot and the chapter both stand`() {
        assertTrue(ReadingSpot.unchanged("Chapter 5.txt|3", "Chapter 5.txt", "Chapter 5.txt", 3))
        assertFalse("next paragraph", ReadingSpot.unchanged("Chapter 5.txt|3", "Chapter 5.txt", "Chapter 5.txt", 4))
        assertFalse(
            "scrolling elsewhere moved where-I-left-off",
            ReadingSpot.unchanged("Chapter 5.txt|3", "Chapter 8.txt", "Chapter 5.txt", 3),
        )
        assertFalse("nothing stored yet", ReadingSpot.unchanged(null, null, "Chapter 5.txt", 3))
    }

    @Test
    fun `null has no spot`() {
        assertNull(ReadingSpot.parse(null))
    }

    @Test
    fun `a missing or garbage paragraph is paragraph 0`() {
        assertEquals(Pair("Chapter 1.txt", 0), ReadingSpot.parse("Chapter 1.txt"))
        assertEquals(Pair("Chapter 1.txt", 0), ReadingSpot.parse("Chapter 1.txt|x"))
        assertEquals(Pair("Chapter 1.txt", 0), ReadingSpot.parse("Chapter 1.txt|"))
        assertEquals(Pair("", 0), ReadingSpot.parse(""))
    }

    @Test
    fun `the key prefixes are the ones already stored on devices`() {
        assertEquals(
            listOf(
                "ttsPos:", "ttsPosAt:", "ttsParaText:", "lastCh:", "lastChAt:",
                "sleepFrom:", "sleepTo:",
            ),
            ReadingSpot.PER_NOVEL,
        )
    }

    @Test
    fun `reading goes on from whichever chapter was read last`() {
        assertEquals("aloud", ReadingSpot.latest("aloud", 20, "shown", 10))
        assertEquals("shown", ReadingSpot.latest("aloud", 10, "shown", 20))
        assertEquals("saved together", "aloud", ReadingSpot.latest("aloud", 10, "shown", 10))
        assertEquals("shown", ReadingSpot.latest("", 20, "shown", 10))
        assertEquals("aloud", ReadingSpot.latest("aloud", 20, null, 0))
        assertNull(ReadingSpot.latest(null, 0, null, 0))
    }
}
