package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

/* The picture viewer's cache held 40 pictures whatever their size; a
   full-screen picture is 4 to 6 MB and the app has no large heap. It
   is now capped in bytes at an eighth of the app's memory. */
class PictureGalleryTest {

    /* THE DEFECT. Pictures were kept by chapter, so an illustrated book
       showed each chapter's first picture in place of all its others. */
    @Test
    fun `each picture of one chapter is its own`() {
        val keys = (0..2).map { PictureGallery.key("Chapter 3.txt", it) } + PictureGallery.key("Chapter 4.txt", 0)
        assertEquals(keys, keys.distinct())
    }

    @Test
    fun `the picture cache gets an eighth of the app's memory`() {
        assertEquals(32 * 1024 * 1024, PictureGallery.cacheBytes(256L * 1024 * 1024))
        assertEquals(64 * 1024 * 1024, PictureGallery.cacheBytes(512L * 1024 * 1024))
    }

    @Test
    fun `the cap stays a usable Int`() {
        assertEquals(Int.MAX_VALUE, PictureGallery.cacheBytes(Long.MAX_VALUE))
        assertEquals(1, PictureGallery.cacheBytes(0L))
        assertEquals(1, PictureGallery.cacheBytes(7L))
    }
}
