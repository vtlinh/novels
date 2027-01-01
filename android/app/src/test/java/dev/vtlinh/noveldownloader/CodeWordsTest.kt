package dev.vtlinh.noveldownloader

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Test

class CodeWordsTest {

    private fun unchanged(text: String) = assertEquals(text, CodeWords.remove(text))

    /* as it was on screen, at the end of a chapter */
    private val code = "e735528c5abb1dfc077561311d11bd3b0bc03c0ffba8bf6abdb17b476776944502c" +
        "9c65acca09e5b829b01f126b741672653a598c4f2b7f1e070b66498ddbce6fa385b951a1f2dd3fd136cae88a68ab9"

    @Test
    fun `a long word of letters and digits goes and the text around it stays`() {
        for (word in listOf(code, code.uppercase(), code.take(16), "aZ9kQ2mW7xR4tY1p")) {
            assertEquals(word, "One.\nTwo.", CodeWords.remove("One.\n$word\nTwo."))
            assertEquals(word, "One.", CodeWords.remove("One.\n$word"))
            assertEquals(word, "He ran. She hid.", CodeWords.remove("He ran. $word She hid."))
            assertEquals(word, "He ran. She hid.", CodeWords.remove("He ran. $word. She hid."))
            assertEquals(word, "He ran.", CodeWords.remove("He ran.$word"))
        }
        assertEquals("One two three.", CodeWords.remove("One $code two $code three."))
    }

    @Test
    fun `long words of a story stay`() {
        for (line in listOf(
            "Her responsibilities were incomprehensible. Nooooooooooooooooo!",
            "He typed e735528c5abb1df and waited.",
            "It cost 10000000000000000 gold.",
            "The 10000000000000000th step, 10000000000000000years ago.",
            "The buffalo became rehabilitated202 with flesh.",
            "A twenty-3-year-old-swordsman with an AK-47-and-a-half.",
            "See https://archive.org/details/canada1535presen17munr for more.",
            "See archive.org/details/canada1535presen17munr.",
            "Write to shadow1234567890123@mail.com or shadow1234567890123.com.",
            "他在2023年的时候终于来到了这座城市里面生活",
            "One\n\n  Two  \n",
        )) unchanged(line)
    }

    /* The font size menu reads as one long word, and is no part of a chapter. */
    @Test
    fun `no captured chapter is touched`() {
        for (path in Manifests.rows("chapters.tsv").map { it.split('\t')[1] }) {
            val page = Jsoup.parse(Manifests.page(path)).body()
            page.select("script, style, select").remove()
            for (p in page.select("p")) p.appendText("\n").prependText("\n")
            for (line in page.wholeText().lines()) assertEquals(path, line, CodeWords.remove(line))
        }
    }
}
