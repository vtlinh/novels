package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
                "readPos:", "readParaText:", "sleepFrom:", "sleepTo:",
            ),
            ReadingSpot.PER_NOVEL,
        )
    }
}
