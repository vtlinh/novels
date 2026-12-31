package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* What is stripped from a sentence before TTS speaks it.

   Google reads a leading quote+dots as "single quote dot dot dot". The
   old default was only the one-character … at column 0, and a literal
   rule for ‘ left the closing ’ standing — two different characters
   that look the same. */
class SpeechTextTest {

    private val punct = SpeechEdits.defaults
        .filter { it.title in setOf("Remove ellipsis at start", "Silence ellipsis", "Silence standalone quotes") }
        .map { it.compiled()!! }

    private fun spoken(text: String) = SpeechText.apply(punct, text)

    /* THE DEFECT. This is the paragraph on the speech-edit test box:
       a curly (or straight) quote, three dots, the line. TTS said
       "single quote dot dot dot End of the road". */
    @Test
    fun `leading quote and dots are silenced`() {
        assertEquals(
            "End of the road, I guess.",
            spoken("'...End of the road, I guess.'"),
        )
        assertEquals(
            "End of the road, I guess.",
            spoken("\u2018...End of the road, I guess.\u2019"),
        )
        assertEquals(
            "End of the road, I guess.",
            spoken("\u2018\u2026End of the road, I guess.\u2019"),
        )
        assertEquals(
            "End of the road, I guess.",
            spoken("\u2026End of the road, I guess."),
        )
        assertEquals(
            "End of the road, I guess.",
            spoken("...End of the road, I guess."),
        )
    }

    @Test
    fun `an apostrophe inside a word is kept`() {
        assertEquals("don't", spoken("don't"))
        assertEquals("I'm sure", spoken("I'm sure"))
    }

    @Test
    fun `a mid-sentence ellipsis is silenced`() {
        assertEquals("Wait then go", spoken("Wait... then go"))
        assertEquals("Wait then go", spoken("Wait\u2026 then go"))
    }

    /* A rule typed as one quote has to hit the other quote too.
       The preview deleted the opener and left the closer, and that
       closer is what the engine then read. */
    @Test
    fun `a literal quote rule matches every quote that looks like it`() {
        val left = Regex(SpeechText.literalPattern("\u2018", false)) to ""
        val straight = Regex(SpeechText.literalPattern("'", false)) to ""
        val text = "\u2018...End of the road, I guess.\u2019"
        assertEquals("...End of the road, I guess.", SpeechText.apply(listOf(left), text))
        assertEquals("...End of the road, I guess.", SpeechText.apply(listOf(straight), text))
    }

    @Test
    fun `a literal quote rule does not eat an apostrophe`() {
        val rule = Regex(SpeechText.literalPattern("'", false)) to ""
        assertEquals("don't", SpeechText.apply(listOf(rule), "don't"))
    }

    @Test
    fun `an empty replacement deletes the match`() {
        val rule = Regex("xyz") to ""
        assertEquals("ab", SpeechText.apply(listOf(rule), "axyzb"))
    }

    @Test
    fun `a non-quote literal is still escaped`() {
        val p = SpeechText.literalPattern("a+b", false)
        assertFalse("the plus must stay a literal", Regex(p).containsMatchIn("aab"))
        assertEquals("a+b", Regex(p).find("xa+by")!!.value)
    }

    /* THE DEFECT. A chapter of shouted dialogue arrives as a sentence
       of only uppercase letters. Google TTS reads that as a shout, and
       a case-sensitive replacement written the way the words are spoken
       never matches. */
    @Test
    fun `an all-caps sentence is spoken in lowercase`() {
        assertEquals(
            "i am the blackwater summoner.",
            SpeechText.apply(emptyList(), "I AM THE BLACKWATER SUMMONER."),
        )
        assertEquals(
            "i am the blackwater summoner.",
            spoken("I AM THE BLACKWATER SUMMONER."),
        )
    }

    @Test
    fun `an all-caps sentence is matched as lowercase`() {
        val rule = Regex("blackwater") to "Black Water"
        assertEquals(
            "i am the Black Water summoner.",
            SpeechText.apply(listOf(rule), "I AM THE BLACKWATER SUMMONER."),
        )
    }

    @Test
    fun `a mixed-case sentence is left alone`() {
        assertEquals(
            "I am the Blackwater Summoner.",
            SpeechText.apply(emptyList(), "I am the Blackwater Summoner."),
        )
        assertEquals("don't shout", SpeechText.foldAllCaps("don't shout"))
    }

    @Test
    fun `a lone capital letter is not folded`() {
        assertEquals("I.", SpeechText.foldAllCaps("I."))
        assertEquals("A.", SpeechText.foldAllCaps("A."))
    }

    @Test
    fun `a sentence with no letters is left alone`() {
        assertEquals("...", SpeechText.foldAllCaps("..."))
        assertEquals("7565.", SpeechText.foldAllCaps("7565."))
    }

    /* The Reading-settings checkbox. Off must leave the shout standing,
       including for a replacement that would have matched the fold. */
    @Test
    fun `folding can be turned off`() {
        assertEquals(
            "I AM THE BLACKWATER SUMMONER.",
            SpeechText.apply(emptyList(), "I AM THE BLACKWATER SUMMONER.", foldCaps = false),
        )
        val rule = Regex("blackwater") to "Black Water"
        assertEquals(
            "I AM THE BLACKWATER SUMMONER.",
            SpeechText.apply(listOf(rule), "I AM THE BLACKWATER SUMMONER.", foldCaps = false),
        )
    }

    @Test
    fun `the reading-settings key is the one the reader stores`() {
        assertEquals("ttsFoldAllCaps", SpeechText.FOLD_ALL_CAPS_KEY)
        assertTrue(SpeechText.FOLD_ALL_CAPS_DEFAULT)
    }

    /* THE DEFECT. A health pair written "8000 over 8000" — the slash rule
       `([\d,.]+)/([\d,.]+)` → "$1 over $2", commas stripped or not — was
       read "eight thousand over eight oh oh oh". The number after "over"
       has to reach the engine in words. */
    @Test
    fun `8000 over 8000 is spoken as eight thousand both times`() {
        assertEquals(
            "Health: eight thousand over eight thousand",
            SpeechText.apply(emptyList(), "Health: 8000 over 8000"),
        )
        assertEquals(
            "Health: eight thousand over eight thousand",
            SpeechText.apply(emptyList(), "Health: 8,000 over 8,000"),
        )
        assertEquals(
            "Health: eight thousand over eight thousand.",
            SpeechText.apply(emptyList(), "Health: 8,000 over 8,000."),
        )
        val slash = Regex("""([\d,.]+)/([\d,.]+)""") to "$1 over $2"
        assertEquals(
            "Health: eight thousand over eight thousand",
            SpeechText.apply(listOf(slash), "Health: 8,000/8,000"),
        )
        /* Another edit strips the thousands commas before this runs. */
        val stripCommas = Regex(",") to ""
        assertEquals(
            "Health: eight thousand over eight thousand",
            SpeechText.apply(listOf(slash, stripCommas), "Health: 8,000/8,000"),
        )
        assertEquals(
            "Health: eight thousand over eight thousand",
            SpeechText.apply(listOf(stripCommas, slash), "Health: 8,000/8,000"),
        )
        /* The reader runs the user's rule, then the built-in edits. */
        val withDefaults = listOf(slash) + SpeechEdits.defaults.mapNotNull { it.compiled() }
        assertEquals(
            "Doctor Watson had eight thousand over eight thousand left.",
            SpeechText.apply(withDefaults, "Dr. Watson had 8,000/8,000 left."),
        )
    }

    @Test
    fun `a round thousand on one side of over is spoken`() {
        assertEquals(
            "8432 over nine thousand",
            SpeechText.apply(emptyList(), "8432 over 9,000"),
        )
        assertEquals(
            "eight million over eighty thousand",
            SpeechText.apply(emptyList(), "8,000,000 over 80,000"),
        )
        assertEquals(
            "twenty one thousand over five hundred",
            SpeechText.apply(emptyList(), "21,000 over 500"),
        )
        assertEquals(
            "one million over two million",
            SpeechText.apply(emptyList(), "1,000,000 over 2,000,000"),
        )
        assertEquals(
            "one hundred one thousand over ten thousand",
            SpeechText.apply(emptyList(), "101,000 over 10,000"),
        )
        assertEquals(
            "two million five hundred thousand over one thousand",
            SpeechText.apply(emptyList(), "2,500,000 over 1000"),
        )
        assertEquals(
            "eight thousand Over eight thousand",
            SpeechText.apply(emptyList(), "8000 Over 8000"),
        )
        assertEquals(
            "eight thousand over eight thousand and nine thousand over nine thousand",
            SpeechText.apply(emptyList(), "8000 over 8000 and 9000 over 9000"),
        )
    }

    @Test
    fun `a number TTS already says stays digits`() {
        assertEquals("3 over 4", SpeechText.apply(emptyList(), "3 over 4"))
        assertEquals("50 over 40", SpeechText.apply(emptyList(), "50 over 40"))
        assertEquals("8432 over 9001", SpeechText.apply(emptyList(), "8432 over 9001"))
        assertEquals(
            "one thousand one hundred over one hundred",
            SpeechText.apply(emptyList(), "1,100 over 100"),
        )
        assertEquals("3.5 over 8", SpeechText.apply(emptyList(), "3.5 over 8"))
        assertEquals(
            "3.5 over eight thousand",
            SpeechText.apply(emptyList(), "3.5 over 8,000"),
        )
    }

    /* THE DEFECT. 300000 anywhere in the sentence, not only beside
       "over", was read "three oh oh oh oh oh". The same for 1000000. */
    @Test
    fun `a bare round number is spoken in words`() {
        assertEquals(
            "around three hundred thousand gold",
            SpeechText.apply(emptyList(), "around 300000 gold"),
        )
        assertEquals(
            "around three hundred thousand gold",
            SpeechText.apply(emptyList(), "around 300,000 gold"),
        )
        assertEquals(
            "in the excess of one million gold",
            SpeechText.apply(emptyList(), "in the excess of 1000000 gold"),
        )
        assertEquals(
            "dealt eight thousand damage",
            SpeechText.apply(emptyList(), "dealt 8000 damage"),
        )
        assertEquals(
            "over eight thousand miles",
            SpeechText.apply(emptyList(), "over 8000 miles"),
        )
        assertEquals(
            "in the year two thousand",
            SpeechText.apply(emptyList(), "in the year 2000"),
        )
        assertEquals(
            "twelve thousand three hundred forty five gold.",
            SpeechText.apply(emptyList(), "12345 gold."),
        )
        assertEquals("the 8000th", SpeechText.apply(emptyList(), "the 8000th"))
        assertEquals("300000.5 stayed", SpeechText.apply(emptyList(), "300000.5 stayed"))
    }

    @Test
    fun `a short number or a year stays digits`() {
        assertEquals("a 30 % cut", SpeechText.apply(emptyList(), "a 30 % cut"))
        assertEquals("in the year 1998", SpeechText.apply(emptyList(), "in the year 1998"))
        assertEquals("in 2024", SpeechText.apply(emptyList(), "in 2024"))
        assertEquals("6:00 a m sharp.", SpeechText.apply(emptyList(), "6:00 a m sharp."))
    }

    @Test
    fun `number spelling can be turned off`() {
        assertEquals(
            "Health: 8000 over 8000",
            SpeechText.apply(emptyList(), "Health: 8000 over 8000", sayNumbers = false),
        )
        assertEquals(
            "8000 over 8000",
            SpeechText.apply(emptyList(), "8000 OVER 8000", sayNumbers = false),
        )
    }

    @Test
    fun `an all-caps over pair is folded and then spoken`() {
        assertEquals(
            "health: eight thousand over eight thousand",
            SpeechText.apply(emptyList(), "HEALTH: 8,000 OVER 8,000"),
        )
    }

    /* THE DEFECT. ". . ." was spoken one dot at a time, and a rule for
       "..." never matched it. */
    @Test
    fun `spaced dots are spoken as one word`() {
        fun plain(text: String) = SpeechText.apply(emptyList(), text)
        assertEquals("Wait ... then go", plain("Wait . . . then go"))
        assertEquals("Wait....", plain("Wait. . . ."))
        assertEquals("Wait ..", plain("Wait . ."))
        assertEquals("Wait ... then", plain("Wait .\u00A0.\u00A0. then"))
        assertEquals("Wait ... then", plain("Wait .   .  . then"))
        assertEquals("...and then", plain(". . .and then"))
        assertEquals("Wait......and then", plain("Wait... . . .and then"))
        assertEquals("Wait....and then", plain("Wait.. . .and then"))
        assertEquals("\u2026\u2026 then", plain("\u2026 \u2026 then"))
    }

    @Test
    fun `a rule for three dots replaces the spaced ones`() {
        val rule = Regex(SpeechText.literalPattern("...", false)) to "pause"
        assertEquals("Wait pause then go", SpeechText.apply(listOf(rule), "Wait . . . then go"))
        val asPrinted = Regex(SpeechText.literalPattern(". . .", false)) to "pause"
        assertEquals("Wait pause then go", SpeechText.apply(listOf(asPrinted), "Wait . . . then go"))
        /* the reader's own rules run before the built-in silence */
        assertEquals("pause", SpeechText.apply(listOf(rule) + punct, ". . ."))
        assertEquals("Wait then go", spoken("Wait . . . then go"))
    }

    @Test
    fun `dots that are not one mark keep their spaces`() {
        for (text in listOf("He left. ...And then", "a. .5 share", "One. Two. Three.", "One.\n. Two")) {
            assertEquals(text, SpeechText.joinSpacedDots(text))
        }
    }
}
