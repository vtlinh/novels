package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.sites.Novelfull
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PaceTest {
    private var now = 1_000_000L
    private fun key() = "pace-test-${java.util.UUID.randomUUID()}"

    private val savedClock = Pace.clock
    private val savedWallClock = Pace.wallClock

    @Before fun fakeClock() { Pace.clock = { now }; Pace.wallClock = { now } }
    @After fun realClock() { Pace.clock = savedClock; Pace.wallClock = savedWallClock }

    @Test
    fun `requests to a paced site start no closer than its gap`() {
        val k = key()
        assertEquals(0L, Pace.claim(k, 1_500))
        assertEquals(1_500L, Pace.claim(k, 1_500))
        now += 1_000
        assertEquals(500L, Pace.claim(k, 1_500))
        now += 500
        assertEquals(0L, Pace.claim(k, 1_500))
    }

    @Test
    fun `an unpaced site is never held`() {
        val k = key()
        repeat(20) { assertEquals(0L, Pace.claim(k, 0)) }
    }

    /* Every chapter in flight gets the same 429. The first closes the gate
       and slows the site; the rest only wait — or one burst would push the
       gap to its ceiling at once. */
    @Test
    fun `a refusal closes the gate once and doubles the gap once`() {
        val k = key()
        assertEquals(0L, Pace.claim(k, 1_500))
        assertEquals(30_000L, Pace.throttled(k, 1_500, null, now))
        assertEquals(0L, Pace.throttled(k, 1_500, null, now))
        assertEquals(0L, Pace.throttled(k, 1_500, null, now))
        assertEquals(30_000L, Pace.claim(k, 1_500))
        now += 30_000
        assertEquals(0L, Pace.claim(k, 1_500))
        assertEquals(3_000L, Pace.claim(k, 1_500))
    }

    @Test
    fun `the wait the site names is the wait taken`() {
        val k = key()
        assertEquals(30_000L, Pace.throttled(k, 1_500, "30", now))
        assertEquals(30_000L, Pace.claim(k, 1_500))
    }

    /* novelfull: no pace of its own, and a 429 that names no wait. It used
       to get no pause at all, and twenty chapters at a time kept asking
       through every retry. Now the whole site waits, then goes one request
       a second. */
    @Test
    fun `an unpaced site that refuses is paused and then paced`() {
        val k = key()
        repeat(20) { assertEquals(0L, Pace.claim(k, 0)) }
        assertEquals(30_000L, Pace.throttled(k, 0, null, now))
        repeat(20) { Pace.release(k, 0) }    // each answered
        repeat(19) { assertEquals(0L, Pace.throttled(k, 0, null, now)) }
        assertEquals(30_000L, Pace.claim(k, 0))
        now += 30_000
        assertEquals(0L, Pace.claim(k, 0))
        assertEquals(1_000L, Pace.claim(k, 0))
    }

    @Test
    fun `refusals in a row wait longer each time, and a page served resets that`() {
        val k = key()
        val waits = (1..9).map {
            val w = Pace.throttled(k, 0, null, now)
            now += w
            w
        }
        val min = 60_000L
        assertEquals(
            listOf(30_000L, min, 2 * min, 4 * min, 8 * min, 16 * min, 32 * min, 60 * min, 60 * min),
            waits,
        )
        Pace.served(k, 0)
        assertEquals(30_000L, Pace.throttled(k, 0, null, now))
    }

    @Test
    fun `the gap stops doubling at ten seconds`() {
        val k = key()
        repeat(10) { now += Pace.throttled(k, 0, null, now); Pace.served(k, 0) }
        assertEquals(0L, Pace.claim(k, 0))
        assertEquals(10_000L, Pace.claim(k, 0))
    }

    /* Back to full speed in steps: 2s, 1s, 0.5s, 0.25s, 0.125s, then the
       site's own — fifty clean pages at each. */
    @Test
    fun `clean stretches ease the gap back to the site's own`() {
        val k = key()
        now += Pace.throttled(k, 0, null, now)
        now += Pace.throttled(k, 0, null, now)    // gap 2s
        val gaps = (1..5).map {
            repeat(50) { Pace.served(k, 0) }
            now += 60_000
            Pace.claim(k, 0)
            Pace.claim(k, 0)
        }
        assertEquals(listOf(1_000L, 500L, 250L, 125L, 0L), gaps)

        val paced = key()
        now += Pace.throttled(paced, 1_500, null, now)   // 3s
        repeat(50) { Pace.served(paced, 1_500) }
        now += 60_000
        assertEquals(0L, Pace.claim(paced, 1_500))
        assertEquals(1_500L, Pace.claim(paced, 1_500))
    }

    /* After a refusal two requests may be out at once, then four, eight …
       every fifty clean pages, and past 64 no limit: back to full speed
       for every novel of the site together, not one burst. */
    @Test
    fun `after a refusal only a few requests are out at once, then more`() {
        val k = key()
        now += Pace.throttled(k, 0, null, now)
        assertEquals(0L, Pace.claim(k, 0))
        now += 1_000
        assertEquals(0L, Pace.claim(k, 0))
        now += 1_000
        assertEquals(50L, Pace.claim(k, 0))     // two out: the third waits
        Pace.release(k, 0)
        assertEquals(0L, Pace.claim(k, 0))
        repeat(2) { Pace.release(k, 0) }
        repeat(4) { repeat(50) { Pace.served(k, 0) } }   // gap down to 0, limit 32
        val limits = (1..3).map {
            now += 10_000
            var out = 0
            while (out < 1000 && Pace.claim(k, 0) == 0L) out++
            repeat(out) { Pace.release(k, 0) }
            repeat(50) { Pace.served(k, 0) }
            out
        }
        assertEquals(listOf(32, 64, 1000), limits)
    }

    /* Twenty requests go out at once and the site names a one-second wait.
       Answers to the ones sent before that pause, arriving after it, are
       the same refusal — counted again, one burst would give the site up. */
    @Test
    fun `a refusal to a request sent before the pause is not a new one`() {
        val k = key()
        val sent = now
        now += 200                          // the first answer comes back
        assertEquals(1_000L, Pace.throttled(k, 0, "1", sent))
        now += 2_000
        repeat(19) { assertEquals(0L, Pace.throttled(k, 0, "1", sent)) }
        assertEquals(0L, Pace.claim(k, 0))
        assertEquals(1_000L, Pace.claim(k, 0))
        assertEquals(60_000L, Pace.throttled(k, 0, null, now))
    }

    @Test
    fun `how long a site is held is what is left of its pause`() {
        val site = object : Site by dev.vtlinh.noveldownloader.sites.Novelfull {
            override val name = key()
        }
        assertEquals(0L, Pace.heldFor(site))
        assertEquals(30_000L, Pace.throttled(site, null, now))
        now += 10_000
        assertEquals(20_000L, Pace.heldFor(site))
        now += 20_000
        assertEquals(0L, Pace.heldFor(site))
    }

    @Test
    fun `Retry-After reads as seconds or as a date`() {
        now = 1_760_000_000_000L    // 2025-10-09T08:53:20Z
        assertEquals(120_000L, Pace.retryAfterMs("120"))
        assertEquals(10_000L, Pace.retryAfterMs("Thu, 09 Oct 2025 08:53:30 GMT"))
        assertEquals(0L, Pace.retryAfterMs("Thu, 09 Oct 2025 08:00:00 GMT"))
        assertNull(Pace.retryAfterMs(null))
        assertNull(Pace.retryAfterMs(""))
        assertNull(Pace.retryAfterMs("-3"))
        assertNull(Pace.retryAfterMs("soon"))
    }

    @Test
    fun `a named wait is kept within bounds`() {
        assertEquals(1_000L, Pace.throttled(key(), 1_500, "0", now))
        assertEquals(3_600_000L, Pace.throttled(key(), 1_500, "86400", now))
    }

    /* Fifty chapters waiting out an hour's pause held fifty threads, and the
       rest of the app had none left to open a chapter with. */
    @Test
    fun `waiting out a pause leaves its thread to others`() = runBlocking {
        val site = object : Site by Novelfull { override val name = key() }
        Pace.throttled(site, "30", now)
        val waiting = async { Pace.await(site) { false } }
        yield()
        assertFalse(waiting.isCompleted)
        now += 30_000   // reached only if the wait gave the one thread back
        assertTrue(waiting.await())
        Pace.release(site)
    }

    @Test
    fun `Stop ends a wait`() = runBlocking {
        val site = object : Site by Novelfull { override val name = key() }
        Pace.throttled(site, "30", now)
        var stop = false
        val waiting = async { Pace.await(site) { stop } }
        yield()
        stop = true
        assertFalse(waiting.await())
    }
}
