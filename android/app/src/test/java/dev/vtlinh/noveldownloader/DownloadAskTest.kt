package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadAskTest {

    @Test
    fun `a chapter page names its novel`() =
        assertEquals("https://truyenfull.today/tu-tien/", novelUrl("https://truyenfull.today/tu-tien/chuong-5/"))

    @Test
    fun `a page that is no novel names none`() {
        assertNull(novelUrl("https://novelfull.com/"))
        assertNull(novelUrl("https://example.com/tu-tien/"))
    }

    /* java.net.URI throws on this one; a shared link like it used to be
       downloaded as typed, which fails the same way later */
    @Test
    fun `an address that cannot be read names none`() =
        assertNull(novelUrl("https://truyenfull.today/tu|tien/"))
}
