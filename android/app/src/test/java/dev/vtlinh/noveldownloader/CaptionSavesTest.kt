package dev.vtlinh.noveldownloader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionSavesTest {

    @Test
    fun `a picture saved after the pass began is reported`() {
        val saves = CaptionSaves()
        val since = saves.count()
        saves.recordSave("s", "Chapter 3.txt")
        assertTrue(saves.savedAfter("s", "Chapter 3.txt", since))
    }

    @Test
    fun `a picture saved before the pass began is not`() {
        val saves = CaptionSaves()
        saves.recordSave("s", "Chapter 3.txt")
        val since = saves.count()
        saves.recordSave("s", "Chapter 4.txt")
        assertFalse(saves.savedAfter("s", "Chapter 3.txt", since))
    }

    @Test
    fun `a chapter never saved is not`() {
        val saves = CaptionSaves()
        val since = saves.count()
        saves.recordSave("s", "Chapter 3.txt")
        assertFalse(saves.savedAfter("s", "Chapter 4.txt", since))
        assertFalse(saves.savedAfter("other", "Chapter 3.txt", since))
    }
}
