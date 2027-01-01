package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmallPicturesTest {

    /* Linh's screenshot: 1200 x 2608, pictures about 1,090 wide. */
    @Test
    fun `kept as wide as the picture list shows it, whichever way the phone is held`() {
        assertEquals(1092, SmallPictures.shownWidth(1200, 2608, 3f))
        assertEquals(1092, SmallPictures.shownWidth(2608, 1200, 3f))
    }

    @Test
    fun `made smaller in proportion, never larger`() {
        assertEquals(1092 to 728, SmallPictures.fitWidth(1536, 1024, 1092))
        assertEquals(1092 to 1638, SmallPictures.fitWidth(1200, 1800, 1092))
        assertEquals(600 to 4000, SmallPictures.fitWidth(600, 4000, 1092))
        assertEquals(1092 to 1, SmallPictures.fitWidth(8000, 1, 1092))
    }

    @Test
    fun `only a picture more than twice too wide is read roughly`() {
        assertEquals(1, SmallPictures.sampleFor(1536, 1092))
        assertEquals(1, SmallPictures.sampleFor(4367, 1092))
        assertEquals(2, SmallPictures.sampleFor(4368, 1092))
        assertEquals(1, SmallPictures.sampleFor(-1, 1092))
    }

    @Test
    fun `a picture already looked up in Slack is not looked up again in its smaller file`() {
        val looked = setOf(
            ChapterImages.captionLookEntry("Chapter 3.txt", "x/scenes/Chapter 3.png"),
            ChapterImages.captionLookEntry("Chapter 33.txt", "x/scenes/Chapter 33.png"),
        )
        val now = ChapterImages.renameCaptionLooks(looked, "Chapter 3.png", "Chapter 3.webp")
        assertFalse(ChapterImages.captionLookDue("Chapter 3.txt", "x/scenes/Chapter 3.webp", "", now))
        assertFalse(ChapterImages.captionLookDue("Chapter 33.txt", "x/scenes/Chapter 33.png", "", now))
        assertTrue(ChapterImages.captionLookDue("Chapter 33.txt", "x/scenes/Chapter 33.webp", "", now))
    }

    @Test
    fun `a picture's own address says which novel folder it is in`() {
        assertEquals("The Novel", ChapterImages.novelFolderNameOf("primary:Novels/The Novel/scenes/Chapter 1.png"))
        assertEquals(null, ChapterImages.novelFolderNameOf("Chapter 1.png"))
    }
}
