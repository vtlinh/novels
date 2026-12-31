package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/* Which chapter each half of a paid batch belongs to today. Answering wrong
   writes one chapter's English under another's name, or pays for it twice. */
class PendingBatchTest {

    private fun batch(files: List<String>, urls: List<String>) =
        PendingBatch("b", files, 0L, 0, null, urls)

    @Test
    fun `a chapter that moved is found by its page`() {
        val b = batch(listOf("Chapter 5.txt"), listOf("https://site/c5/"))
        assertEquals("Chapter 6.txt", b.nameNow(0, mapOf("https://site/c5/" to "Chapter 6.txt")))
    }

    @Test
    fun `a page that is gone does not fall back to the old name`() {
        val b = batch(listOf("Chapter 5.txt"), listOf("https://site/c5/"))
        assertNull(b.nameNow(0, mapOf("https://site/other/" to "Chapter 5.txt")))
    }

    @Test
    fun `without a page the submitted name answers`() {
        val b = batch(listOf("Chapter 5.txt", "Chapter 6.txt"), listOf(""))
        assertEquals("Chapter 5.txt", b.nameNow(0, emptyMap()))
        assertEquals("Chapter 6.txt", b.nameNow(1, emptyMap()))
        assertNull(b.nameNow(2, emptyMap()))
        assertNull(b.nameNow(-1, emptyMap()))
    }
}
