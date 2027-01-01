package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadAskTest {

    @Test
    fun `a chapter page names its novel`() =
        assertEquals("https://truyenfull.today/tu-tien/", Sites.novelUrl("https://truyenfull.today/tu-tien/chuong-5/"))

    @Test
    fun `a page that is no novel names none`() {
        assertNull(Sites.novelUrl("https://novelfull.com/"))
        assertNull(Sites.novelUrl("https://example.com/tu-tien/"))
    }

    /* java.net.URI throws on this one; a browser does not */
    @Test
    fun `an address holding an odd character still names its novel`() =
        assertEquals("https://truyenfull.today/tu|tien/", Sites.novelUrl("https://truyenfull.today/tu|tien/chuong-3/"))
}
