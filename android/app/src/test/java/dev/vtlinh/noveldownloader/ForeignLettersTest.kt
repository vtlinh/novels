package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

/* What the "Other languages" reading setting leaves out of a chapter. */
class ForeignLettersTest {

    /* enough English around `line` that the chapter is not mostly foreign */
    private fun inChapter(line: String): String {
        val lines = ForeignLetters.hide("Chapter 1\n$line\n${"He walked on. ".repeat(20)}").split('\n')
        assertEquals(3, lines.size)
        return lines[1]
    }

    private fun unchanged(line: String) = assertEquals(line, inChapter(line))

    @Test
    fun `other alphabets go`() {
        assertEquals("Hello there.", inChapter("Hello 世界 there."))
        assertEquals("Hello there.", inChapter("Hello 안녕하세요 there."))
        assertEquals("Hello there.", inChapter("Hello привет мир there."))
        assertEquals("Hello there.", inChapter("Hello ラーメン there."))
        assertEquals("Hello there.", inChapter("Hello か\u3099 there."))
        assertEquals("Hello there.", inChapter("Hello สวัสดี there."))
        assertEquals("Hello there.", inChapter("Hello \uD840\uDC00 there."))
    }

    @Test
    fun `English and Vietnamese stay, accents composed or not`() {
        unchanged("Người đàn ông ấy đã ở đây từ rất lâu, Đường Tam nói.")
        unchanged("Ngu\u031Bo\u031B\u0300i")
        unchanged("A naïve façade, said Müller.")
    }

    @Test
    fun `digits, punctuation, symbols and emojis stay`() {
        unchanged("“Wait…” — 3.5% of \$40 (or €37), right?!  ‘Yes’ ★ → 【Level 2】")
        unchanged("Nice 👍🏽 ❤️ 👨‍👩‍👧 ㊗️ 🇻🇳")
        unchanged("⁂")
    }

    @Test
    fun `foreign words become one space, or nothing at either end`() {
        assertEquals("One two", inChapter("One世界two"))
        assertEquals("One two", inChapter("One  世界  안녕  two"))
        assertEquals("The end.", inChapter("The end 世界."))
        assertEquals("The end", inChapter("The end 世界"))
        assertEquals("“Hello”", inChapter("“世界 Hello 世界”"))
        assertEquals("\"Hello\"", inChapter("\"世界 Hello 世界\""))
        assertEquals("He said \"Hi\"", inChapter("He said 世界 \"Hi\""))
        assertEquals("\"Hi\" there", inChapter("\"Hi\"世界 there"))
        assertEquals("said \"Hi\"", inChapter("said世界\"Hi\""))
        assertEquals("One two", inChapter("One\u3000世界\u3000two"))
        assertEquals("The end。", inChapter("The end 世界。"))
        assertEquals("Stop. Go.", inChapter("Stop. 世界 Go."))
        assertEquals("He met Zhang San, who bowed.", inChapter("He met Zhang San 张三, who bowed."))
        assertEquals("Hello", inChapter("世界 Hello"))
        assertEquals("One two", inChapter("One 你好，世界 two"))
    }

    @Test
    fun `a pair around only foreign words goes with them`() {
        assertEquals("Zhang San said.", inChapter("Zhang San (张三) said."))
        assertEquals("Zhang San, said.", inChapter("Zhang San (张三, 李四), said."))
        assertEquals("The Book of it", inChapter("The Book 《「道德经」》 of it"))
        assertEquals("【Fire 2】", inChapter("【火 Fire 2】"))
        assertEquals("Oh (no", inChapter("Oh (张 no"))
    }

    /* the reading spot is a count of lines */
    @Test
    fun `a wholly foreign line is emptied, not removed`() {
        assertEquals("", inChapter("他说：“你好！”"))
        assertEquals("😀", inChapter("他说 😀"))
    }

    @Test
    fun `a wholly foreign heading is kept`() {
        val rest = "\n" + "He walked on. ".repeat(20)
        assertEquals("第一章 开始$rest", ForeignLetters.hide("第一章 开始$rest"))
        assertEquals("Chapter 1$rest", ForeignLetters.hide("Chapter 1 开始$rest"))
    }

    @Test
    fun `a chapter mostly in another language is left whole`() {
        val text = "第一章\n他说，你好。\nOK."
        assertEquals(text, ForeignLetters.hide(text))
    }
}
