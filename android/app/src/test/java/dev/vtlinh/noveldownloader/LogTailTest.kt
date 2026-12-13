package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

/* The Logs screen appends only what LogTail says is new, so a wrong count
   shows a line twice or never. */
class LogTailTest {

    @Test
    fun `a plain append counts the new lines`() {
        assertEquals(2, LogTail.added(listOf("a", "b"), listOf("a", "b", "c", "d")))
    }

    @Test
    fun `at the cap the head drops while the tail grows`() {
        val old = (1..400).map { "line $it" }
        val new = (3..403).map { "line $it" }
        assertEquals(3, LogTail.added(old, new))
    }

    @Test
    fun `a repeated line is one new line, not a fresh log`() {
        assertEquals(1, LogTail.added(listOf("a", "b", "b"), listOf("a", "b", "b", "b")))
        assertEquals(1, LogTail.added(listOf("x", "x"), listOf("x", "x", "x")))
    }

    @Test
    fun `a cleared or replaced log has no overlap`() {
        assertEquals(-1, LogTail.added(listOf("a", "b"), emptyList()))
        assertEquals(-1, LogTail.added(listOf("a", "b"), listOf("c", "d")))
    }

    @Test
    fun `identical snapshots add nothing`() {
        assertEquals(0, LogTail.added(listOf("a", "b", "c"), listOf("a", "b", "c")))
    }

    @Test
    fun `everything is new after an empty log`() {
        assertEquals(2, LogTail.added(emptyList(), listOf("a", "b")))
    }
}
