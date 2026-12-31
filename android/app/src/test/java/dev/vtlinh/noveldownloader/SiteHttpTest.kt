package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.sites.Truyenfull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/* What an answer from a site means, asked of a real server on this machine. */
class SiteHttpTest {

    private var now = 5_000_000L
    private val savedClock = Pace.clock

    @Before fun fakeClock() { Pace.clock = { now } }
    @After fun realClock() { Pace.clock = savedClock }

    /* a gate of its own, so nothing here slows another test's site */
    private val site = object : Site by Truyenfull {
        override val name = "http-test-${java.util.UUID.randomUUID()}"
    }

    /* Answers one request with `raw` and hands `ask` the address to use. The
       request's first line and headers come back beside the result. */
    private fun <T> serving(raw: String, ask: (String) -> T): Pair<T, String> {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val seen = StringBuilder()
            val t = thread {
                server.accept().use { s ->
                    val input = s.getInputStream().bufferedReader()
                    while (true) seen.appendLine(input.readLine()?.ifEmpty { null } ?: break)
                    s.getOutputStream().apply { write(raw.toByteArray()); flush() }
                }
            }
            val got = ask("http://127.0.0.1:${server.localPort}/x")
            t.join(5_000)
            return got to seen.toString()
        }
    }

    private fun response(status: String, body: String = "", header: String = "") =
        "HTTP/1.1 $status\r\n${header}Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"

    @Test
    fun `a page is asked for as a phone's browser would, and read whole`() {
        val (res, request) = serving(response("200 OK", "<p>Chương 1</p>")) {
            SiteHttp.page(SiteHttp.newClient(), it)
        }
        assertEquals("<p>Chương 1</p>", res.body)
        assertTrue(request, "User-Agent: ${DownloadEngine.UA}" in request)
        assertTrue(request, "Accept-Language: vi,en;q=0.8" in request)
    }

    @Test
    fun `a refusal closes the site's gate for as long as it asked`() {
        val (res, _) = serving(response("429 Too Many Requests", "wait", "Retry-After: 90\r\n")) {
            SiteHttp.page(SiteHttp.newClient(), it)
        }
        assertNull("the refusal's own text is not a page", res.body)
        assertTrue(res.slowDown)
        assertEquals(90_000L, SiteHttp.report(site, res, now))
        assertEquals(90_000L, Pace.heldFor(site))
    }

    @Test
    fun `a missing page is gone and closes nothing`() {
        val (res, _) = serving(response("404 Not Found", "nope")) { SiteHttp.page(SiteHttp.newClient(), it) }
        assertTrue(res.gone)
        assertEquals(0L, SiteHttp.report(site, res, now))
        assertEquals(0L, Pace.heldFor(site))
    }

    @Test
    fun `an address nobody answers is no answer, not a missing page`() {
        val port = ServerSocket(0).use { it.localPort }
        for (url in listOf("http://127.0.0.1:$port/x", "")) {
            val res = SiteHttp.page(SiteHttp.newClient(), url)
            assertNull(res.body)
            assertEquals(0, res.status)
            assertFalse(res.gone || res.slowDown)
        }
    }

    @Test
    fun `a book file is asked for with the form its page names`() {
        val (res, request) = serving(response("200 OK", "PK-epub")) {
            SiteHttp.file(SiteHttp.newClient(), FileRequest(it, mapOf("go" to "download.7")))
        }
        assertEquals("PK-epub", res.body!!.toString(Charsets.UTF_8))
        assertTrue(request, request.startsWith("POST /x"))
        assertTrue(request, "Content-Length: 13" in request)
    }
}
