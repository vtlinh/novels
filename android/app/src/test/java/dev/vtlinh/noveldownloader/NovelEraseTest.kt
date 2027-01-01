package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* Which prefs a failed Library delete may touch. The folder wipe is
   SAF; the decision of whether the listen spot survives is here. */
class NovelEraseTest {

    @Test
    fun `a successful delete clears the place and the finished mark`() {
        val keys = NovelErase.prefKeys("foo", emptySet())
        assertTrue("ttsPos:foo" in keys)
        assertTrue("lastCh:foo" in keys)
        assertTrue("novelRead:foo" in keys)
        assertFalse(keys.any { !it.endsWith("foo") })
    }

    @Test
    fun `an erase forgets the novel's spent caption looks`() {
        assertTrue(ChapterImages.CAPTION_LOOKED_PREFIX + "s" in NovelErase.prefKeys("s", emptySet()))
    }

    /* Erase left lastChAt, ttsPosAt and the sleep-timer marks behind, so a
       novel added again under the same slug inherited them. */
    @Test
    fun `a successful delete clears every reading-spot key`() {
        val keys = NovelErase.prefKeys("foo", emptySet())
        for (p in ReadingSpot.PER_NOVEL) assertTrue("$p must be cleared", "${p}foo" in keys)
        for (p in listOf("lastChAt:", "ttsPosAt:", "sleepFrom:", "sleepTo:")) {
            assertTrue("$p must be cleared", "${p}foo" in keys)
        }
    }

    @Test
    fun `a novel added again may have pictures made again`() {
        val stored = setOf("imgAuto:foo:Chapter 3.txt", "imgAuto:foo-2:Chapter 3.txt", "autoImage:foo", "autoImageGlobal")
        assertEquals(setOf("imgAuto:foo:Chapter 3.txt", "autoImage:foo"), NovelErase.prefKeys("foo", stored).toSet() intersect stored)
    }
}
