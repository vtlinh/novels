package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

/* Opening a novel while another one is being read aloud. */
class ReaderStackTest {

    private val readingA = ReaderStack.Open("a", holdsTts = true)
    private val idleA = ReaderStack.Open("a", holdsTts = false)
    private val lookingAtB = ReaderStack.Open("b", holdsTts = false)

    private fun check(open: List<ReaderStack.Open>, slug: String, close: List<Int>, reuse: Boolean) =
        assertEquals(ReaderStack.Plan(close, reuse), ReaderStack.plan(open, slug))

    @Test
    fun `nothing open starts a reader`() = check(emptyList(), "a", emptyList(), reuse = false)

    /* THE DEFECT: this rebuilt the reader of A into one of B, mid-sentence. */
    @Test
    fun `another novel opens beside the one being read aloud`() =
        check(listOf(readingA), "b", emptyList(), reuse = false)

    @Test
    fun `the novel being read aloud comes back as it is`() =
        check(listOf(readingA), "a", emptyList(), reuse = true)

    @Test
    fun `going back to the novel being read closes the one only looked at`() {
        check(listOf(readingA, lookingAtB), "a", listOf(1), reuse = true)
        check(listOf(lookingAtB, readingA), "a", listOf(0), reuse = true)
    }

    @Test
    fun `a third novel replaces the one only looked at`() =
        check(listOf(readingA, lookingAtB), "c", listOf(1), reuse = false)

    /* With two open the system could hand B to the reader of A. */
    @Test
    fun `reopening the novel only looked at never lands on the one being read`() =
        check(listOf(readingA, lookingAtB), "b", listOf(1), reuse = false)

    @Test
    fun `a reader that is not reading aloud gives way`() {
        check(listOf(idleA), "b", listOf(0), reuse = false)
        check(listOf(idleA), "a", emptyList(), reuse = true)
    }
}
