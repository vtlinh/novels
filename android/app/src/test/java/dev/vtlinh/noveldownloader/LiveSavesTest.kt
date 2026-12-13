package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/* What an open chapter list is told about chapters saved while it shows a
   listing. LiveSaves is process-wide, so every test keys its own novels by a
   folder no other test uses. */
class LiveSavesTest {

    private val folder = "content://test/" + System.nanoTime()

    @Test
    fun `names come back in the order they were saved`() {
        LiveSaves.added(folder, "a", "Chapter 3.txt")
        LiveSaves.added(folder, "a", "Chapter 1.txt")
        LiveSaves.added(folder, "a", "Chapter 2.txt")
        val s = LiveSaves.snapshot(folder, "a")
        assertEquals(3, s.total)
        assertEquals(listOf("Chapter 3.txt", "Chapter 1.txt", "Chapter 2.txt"), s.added)
    }

    @Test
    fun `from returns only the tail, and is clamped`() {
        for (i in 1..4) LiveSaves.added(folder, "a", "Chapter $i.txt")
        assertEquals(listOf("Chapter 3.txt", "Chapter 4.txt"), LiveSaves.snapshot(folder, "a", from = 2).added)
        val past = LiveSaves.snapshot(folder, "a", from = 99)
        assertEquals(4, past.total)
        assertTrue(past.added.isEmpty())
        assertEquals(4, LiveSaves.snapshot(folder, "a", from = -3).added.size)
    }

    /* A copy: names saved after the snapshot must not appear in it. */
    @Test
    fun `a snapshot does not change when more names arrive`() {
        LiveSaves.added(folder, "a", "Chapter 1.txt")
        val s = LiveSaves.snapshot(folder, "a")
        LiveSaves.added(folder, "a", "Chapter 2.txt")
        assertEquals(listOf("Chapter 1.txt"), s.added)
    }

    @Test
    fun `reset empties one novel and moves only its generation`() {
        LiveSaves.added(folder, "a", "Chapter 1.txt")
        LiveSaves.added(folder, "b", "Chapter 1.txt")
        val a0 = LiveSaves.snapshot(folder, "a").generation
        val b0 = LiveSaves.snapshot(folder, "b").generation
        LiveSaves.reset(folder, "a")
        val a1 = LiveSaves.snapshot(folder, "a")
        val b1 = LiveSaves.snapshot(folder, "b")
        assertNotEquals(a0, a1.generation)
        assertEquals(0, a1.total)
        assertEquals(b0, b1.generation)
        assertEquals(listOf("Chapter 1.txt"), b1.added)
    }

    /* The reason resetAll has a library-wide counter: a novel nothing has
       touched in this process must still move on. */
    @Test
    fun `resetAll moves the generation of a novel never touched`() {
        val g0 = LiveSaves.snapshot(folder, "never").generation
        LiveSaves.resetAll()
        assertNotEquals(g0, LiveSaves.snapshot(folder, "never").generation)
    }

    @Test
    fun `resetAll forgets every novel's names`() {
        LiveSaves.added(folder, "a", "Chapter 1.txt")
        LiveSaves.resetAll()
        assertEquals(0, LiveSaves.snapshot(folder, "a").total)
    }

    @Test
    fun `two novels do not see each other's names`() {
        LiveSaves.added(folder, "a", "Chapter 1.txt")
        LiveSaves.added(folder, "b", "Chapter 9.txt")
        LiveSaves.added("$folder/other", "a", "Chapter 5.txt")
        assertEquals(listOf("Chapter 1.txt"), LiveSaves.snapshot(folder, "a").added)
        assertEquals(listOf("Chapter 9.txt"), LiveSaves.snapshot(folder, "b").added)
    }
}
