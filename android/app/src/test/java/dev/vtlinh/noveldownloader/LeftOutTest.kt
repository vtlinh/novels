package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

/* What the voice says of a chapter with something left out, and where the
   page says it is. */
class LeftOutTest {

    /* each sentence as spoken, and as it is highlighted on the page */
    private fun read(text: String): List<Pair<String, String>> {
        val (stamps, foreignWords) = LeftOut.find(text, foreign = true)
        val spoken = LeftOut.blank(text, stamps + foreignWords)
        assertEquals(text.length, spoken.length)
        val out = ArrayList<Pair<String, String>>()
        var at = ReaderPlace(0, 0)
        while (true) {
            val (from, to) = ReaderText.nextSpoken(listOf(spoken), at) ?: return out
            out.add(
                LeftOut.closeGaps(spoken.substring(from.off, to.off)) to
                    text.substring(from.off, to.off).trim(),
            )
            at = to
        }
    }

    @Test
    fun `a stamp is passed over and the sentence after it is highlighted alone`() {
        assertEquals(
            listOf("Near zero." to "Near zero.", "Ren ran." to "Ren ran."),
            read("Near zero. pan,d a-n0vel. c-o-m Ren ran."),
        )
    }

    @Test
    fun `a line that is only a stamp is no sentence`() {
        assertEquals(
            listOf("One." to "One.", "Two." to "Two."),
            read("One.\npᴀɴᴅᴀ ɴ0ᴠᴇʟ\n .ᴄᴏᴍ\nTwo."),
        )
    }

    @Test
    fun `foreign words inside a sentence leave no hole in it`() {
        assertEquals(
            listOf("He met Zhang San, who bowed." to "He met Zhang San 张三, who bowed."),
            read("He met Zhang San 张三, who bowed."),
        )
        assertEquals(listOf("One two." to "One 你好，世界 two."), read("One 你好，世界 two."))
        assertEquals(listOf("The end." to "The end 世界."), read("The end 世界."))
        assertEquals("In the ’90s, he left.", read("In the ’90s, 张三 he left.").single().first)
    }

    @Test
    fun `a foreign line with a stamp in it is no sentence`() {
        val rest = "He walked on. ".repeat(20).trim()
        assertEquals("He walked on.", read("One.\n他说：“你好！” pᴀɴᴅᴀ ɴ0ᴠᴇʟ\n$rest")[1].first)
    }

    @Test
    fun `a stamp's own line does not count as a paragraph`() {
        val vi = "Một\npᴀɴᴅᴀ ɴ0ᴠᴇʟ\nHai\n\nBa"
        val en = "One\nTwo\n\nThree"
        val numbered = LeftOut.blank(vi, SiteStamps.ranges(vi))
        for ((a, b) in listOf("Một" to "One", "Hai" to "Two", "Ba" to "Three")) {
            val para = ReaderText.paragraphIndex(en, en.indexOf(b))
            assertEquals(para, ReaderText.paragraphIndex(numbered, vi.indexOf(a)))
            assertEquals(vi.indexOf(a), ReaderText.offsetOfPara(numbered, para))
        }
    }
}
