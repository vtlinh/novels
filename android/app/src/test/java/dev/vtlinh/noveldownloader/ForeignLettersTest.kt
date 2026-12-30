package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

/* What the setting for other languages dims and leaves unspoken in a chapter. */
class ForeignLettersTest {

    /* The line with [] around each part left out. There is enough English
       around it that the chapter is not mostly foreign. */
    private fun inChapter(line: String): String {
        val before = "Chapter 1\n"
        val text = "$before$line\n${"He walked on. ".repeat(20)}"
        return ForeignLetters.ranges(text).reversed().fold(line) { out, r ->
            val at = r.first - before.length
            val end = r.last + 1 - before.length
            out.substring(0, at) + "[" + out.substring(at, end) + "]" + out.substring(end)
        }
    }

    private fun unchanged(line: String) = assertEquals(line, inChapter(line))

    @Test
    fun `other alphabets are left out`() {
        for (word in listOf("世界", "안녕하세요", "привет мир", "ラーメン", "か\u3099", "สวัสดี", "\uD840\uDC00")) {
            assertEquals("Hello [$word] there.", inChapter("Hello $word there."))
        }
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
    fun `foreign words side by side go as one piece`() {
        assertEquals("One[世界]two", inChapter("One世界two"))
        assertEquals("One  [世界  안녕]  two", inChapter("One  世界  안녕  two"))
        assertEquals("One [你好，世界] two", inChapter("One 你好，世界 two"))
        assertEquals("“[世界] Hello [世界]”", inChapter("“世界 Hello 世界”"))
        assertEquals("The end [世界].", inChapter("The end 世界."))
    }

    @Test
    fun `a pair around only foreign words goes with them`() {
        assertEquals("Zhang San [(张三)] said.", inChapter("Zhang San (张三) said."))
        assertEquals("Zhang San [(张三, 李四)], said.", inChapter("Zhang San (张三, 李四), said."))
        assertEquals("The Book [《「道德经」》] of it", inChapter("The Book 《「道德经」》 of it"))
        assertEquals("【[火] Fire 2】", inChapter("【火 Fire 2】"))
        assertEquals("Oh ([张] no", inChapter("Oh (张 no"))
    }

    @Test
    fun `a line with nothing else in it goes whole`() {
        assertEquals("[他说：“你好！”]", inChapter("他说：“你好！”"))
        assertEquals("[他说] 😀", inChapter("他说 😀"))
    }

    @Test
    fun `a wholly foreign heading is kept`() {
        val rest = "\n" + "He walked on. ".repeat(20)
        assertEquals(emptyList<IntRange>(), ForeignLetters.ranges("第一章 开始$rest"))
        assertEquals(listOf(10..11), ForeignLetters.ranges("Chapter 1 开始$rest"))
    }

    @Test
    fun `a chapter mostly in another language is left whole`() {
        assertEquals(emptyList<IntRange>(), ForeignLetters.ranges("第一章\n他说，你好。\nOK."))
    }
}
