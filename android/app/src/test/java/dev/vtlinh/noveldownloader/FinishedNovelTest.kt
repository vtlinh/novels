package dev.vtlinh.noveldownloader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* When the end of reading aloud is the end of the story. */
class FinishedNovelTest {

    private fun finished(
        complete: Boolean = true,
        total: Int = 100,
        local: Int = 100,
        ttsPos: String? = "Chapter 100.txt|9",
    ) = FinishedNovel.isFinished(complete, total, local, ttsPos)

    @Test
    fun `a complete novel with every chapter here is finished`() {
        assertTrue(finished())
        assertTrue("files past the site's count", finished(local = 101))
    }

    @Test
    fun `an ongoing novel is not, however far it was read`() {
        assertFalse(finished(complete = false))
    }

    @Test
    fun `only the first part downloaded is not the end`() {
        assertFalse(finished(local = 40, ttsPos = "Chapter 40.txt|9"))
    }

    @Test
    fun `chapters missing further back do not matter at the last one`() {
        assertTrue(finished(local = 98))
        assertTrue(finished(local = 98, ttsPos = "Chapter 99-100.txt|9"))
    }

    @Test
    fun `names that are not numbered like the site's count go by the count`() {
        assertTrue(finished(total = 110, local = 110))
        assertTrue(finished(ttsPos = null))
    }

    @Test
    fun `a novel marked complete by hand that no site has counted`() {
        assertTrue(finished(total = -1, local = 12, ttsPos = "Chapter 12.txt|9"))
        assertFalse(finished(total = -1, local = 0, ttsPos = null))
    }
}
