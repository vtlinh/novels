package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.sites.Novelfull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAddressTest {

    @Test
    fun `an ordinary address`() {
        val u = " https://WWW.Truyenfullmoi.com:443/a/chuong-12/?x=1#top "
        assertEquals("www.truyenfullmoi.com", WebAddress.host(u))
        assertEquals("truyenfullmoi.com", WebAddress.site(u))
        assertEquals("/a/chuong-12/", WebAddress.path(u))
        assertEquals("chuong-12", WebAddress.lastSegment(u))
    }

    /* java.net.URI refuses all of these; a browser opens them */
    @Test
    fun `an address with characters a browser accepts is still read`() {
        val spaced = "https://read-novel.com/novel7-x/chapter6-no-problem- 5.html?p=2"
        assertEquals("read-novel.com", WebAddress.host(spaced))
        assertEquals("/novel7-x/chapter6-no-problem- 5.html", WebAddress.path(spaced))
        assertEquals("novelfull.com", Sites.website("https://www.novelfull.com/a|b.html"))
        assertEquals("a|b", Novelfull.normalize("https://novelfull.com/a|b.html").second)
    }

    @Test
    fun `a name before the host is not the host`() {
        assertEquals("evil.com", WebAddress.host("https://novelfull.com|x@evil.com/a"))
        assertNull(Sites.forUrl("https://novelfull.com|x@evil.com/a"))
    }

    @Test
    fun `a backslash is a slash, as in a browser`() {
        assertEquals("evil.com", WebAddress.host("https://evil.com\\@novelfull.com/x"))
        val typed = "https://novelfull.com\\the-mech-touch.html"
        assertEquals("https://novelfull.com/the-mech-touch.html", Sites.forUrl(typed)!!.normalize(typed).first)
    }

    @Test
    fun `no address has no host`() {
        for (u in listOf("", "novelfull.com", "chuong 12", "mailto:a")) assertNull(u, WebAddress.host(u))
    }

    @Test
    fun `one chapter under a site's two hosts is the same page`() {
        val a = "https://truyenfull.today/tu-tien/chuong-1/"
        assertTrue(WebAddress.sameElsewhere(a, "https://truyenfull.live/tu-tien/chuong-1"))
        assertFalse(WebAddress.sameElsewhere(a, "https://truyenfull.live/tu-tien/chuong-2/"))
        assertFalse(WebAddress.sameElsewhere(a, "https://truyenfull.today/tu-tien/chuong-1/"))
        assertFalse(WebAddress.sameElsewhere("https://a.com/", "https://b.com/"))
    }

    /* shared from a browser or an old bookmark; normalize answers https */
    @Test
    fun `a site is known with or without www and by either scheme`() {
        for (host in listOf("novelfull.com", "www.novelfull.com")) for (s in listOf("http", "https")) {
            val u = "$s://$host/the-mech-touch.html"
            assertEquals("novelfull", Sites.forUrl(u)?.name)
            assertEquals("https://novelfull.com/the-mech-touch.html", Sites.forUrl(u)!!.normalize(u).first)
        }
        assertNull(Sites.forUrl("ftp://novelfull.com/x.html"))
        assertNull(Sites.forUrl("https://novelfull.com.evil.com/x.html"))
    }
}
