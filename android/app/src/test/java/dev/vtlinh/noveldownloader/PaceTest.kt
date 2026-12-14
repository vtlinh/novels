package dev.vtlinh.noveldownloader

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

    @Before fun fakeClock() { Pace.clock = { now }; Pace.wallClock = { now } }
    @After fun realClock() {
        Pace.clock = { System.nanoTime() / 1_000_000 }
        Pace.wallClock = System::currentTimeMillis
    }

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
        repeat(19) { assertEquals(0L, Pace.throttled(k, 0, null, now)) }
        assertEquals(30_000L, Pace.claim(k, 0))
        now += 30_000
        assertEquals(0L, Pace.claim(k, 0))
        assertEquals(1_000L, Pace.claim(k, 0))
    }

    @Test
    fun `refusals in a row wait longer each time, and a page served resets that`() {
        val k = key()
        val waits = (1..6).map {
            val w = Pace.throttled(k, 0, null, now)
            now += w
            w
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L), waits)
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

    /* After six refusals with no page between, the run stops asking for half
       an hour — or until the reader starts a download again. */
    @Test
    fun `a site that keeps refusing is left alone`() {
        val k = key()
        repeat(5) { now += Pace.throttled(k, 0, null, now) }
        assertFalse(Pace.refusing(k, 0))
        now += Pace.throttled(k, 0, null, now)
        assertTrue(Pace.refusing(k, 0))
        now += 30 * 60_000L
        assertFalse(Pace.refusing(k, 0))
    }

    @Test
    fun `a long clean stretch eases the gap, but not back to a burst`() {
        val k = key()
        now += Pace.throttled(k, 0, null, now)
        now += Pace.throttled(k, 0, null, now)    // gap 2s
        repeat(100) { Pace.served(k, 0) }         // 1s
        assertEquals(0L, Pace.claim(k, 0))
        assertEquals(1_000L, Pace.claim(k, 0))
        now += 1_000
        repeat(300) { Pace.served(k, 0) }         // two a second, and no faster
        assertEquals(0L, Pace.claim(k, 0))
        assertEquals(500L, Pace.claim(k, 0))

        val paced = key()
        now += Pace.throttled(paced, 1_500, null, now)   // 3s
        repeat(100) { Pace.served(paced, 1_500) }
        assertEquals(0L, Pace.claim(paced, 1_500))
        assertEquals(1_500L, Pace.claim(paced, 1_500))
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
        assertEquals(1_000L, Pace.claim(k, 0) + Pace.claim(k, 0))
        assertEquals(60_000L, Pace.throttled(k, 0, null, now))
    }

    @Test
    fun `how long a site is held covers a pause and a give-up`() {
        val site = object : Site by dev.vtlinh.noveldownloader.sites.Novelfull {
            override val name = key()
        }
        assertEquals(0L, Pace.heldFor(site))
        assertEquals(30_000L, Pace.throttled(site, null, now))
        assertEquals(30_000L, Pace.heldFor(site))
        now += 30_000
        repeat(4) { now += Pace.throttled(site, null, now) }
        Pace.throttled(site, null, now)    // the sixth in a row
        assertEquals(30 * 60_000L, Pace.heldFor(site))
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
        assertEquals(300_000L, Pace.throttled(key(), 1_500, "86400", now))
    }
}
