package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterImagePreviewTest {

    @Test
    fun `the reader picture button is on every chapter`() {
        assertTrue(ChapterImagePreview.shouldShowReaderButton())
    }

    @Test
    fun `the chapter list picture button is only on pictured chapters`() {
        assertTrue(ChapterImagePreview.shouldShowListButton(true))
        assertFalse(ChapterImagePreview.shouldShowListButton(false))
    }

    /* THE DEFECT. A focusable picture button ate the row tap, so
       pictured chapters opened only from the mark. The button
       stays; it just must not take focus. */
    @Test
    fun `a pictured chapter still opens from a tap on the name`() {
        assertFalse(ChapterImagePreview.listButtonTakesFocus())
    }

    @Test
    fun `opening a pictured chapter shows the dialog once`() {
        assertTrue(ChapterImagePreview.shouldAutoOpen(true, true, false))
        assertFalse(ChapterImagePreview.shouldAutoOpen(true, true, true))
        assertFalse(ChapterImagePreview.shouldAutoOpen(true, false, false))
        assertFalse(ChapterImagePreview.shouldAutoOpen(false, true, false))
    }
}
