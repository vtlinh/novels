package dev.vtlinh.noveldownloader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListingShiftTest {

    private val headings = (1..40).map { "Chapter $it: title $it" }

    private fun shift(held: List<Pair<Int, String>>, now: List<String>) =
        runBlocking { ListingShift.find(held) { listOfNotNull(now.getOrNull(it)) } }

    private val held = listOf(10 to headings[10], 14 to headings[14])

    @Test
    fun `chapters inserted or dropped before the place move it by that many`() {
        assertEquals(0, shift(held, headings))
        assertEquals(2, shift(held, listOf("Prologue", "Notice") + headings))
        assertEquals(-3, shift(held, headings.drop(3)))
    }

    @Test
    fun `a chapter dropped from the middle of what is held fits nowhere`() {
        assertNull(shift(held, headings - headings[12]))
        assertNull(shift(held, headings.drop(9)))
    }

    @Test
    fun `nothing held fits as it is`() = assertEquals(0, shift(emptyList(), headings))

    @Test
    fun `only chapters added at the end extend a listing`() {
        val old = listOf("Chapter 1.txt", "Chapter 2.txt")
        assertTrue(ListingShift.extends(old + "Chapter 3.txt", old))
        assertFalse(ListingShift.extends(old, old))
        assertFalse(ListingShift.extends(listOf("Chapter 0.txt") + old, old))
    }
}
