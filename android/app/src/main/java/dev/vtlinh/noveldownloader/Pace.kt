package dev.vtlinh.noveldownloader

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/* One gate per site, shared by every request the app sends it: a download,
   the listing pages of another, a status sweep running three novels wide.
   Per engine would not do — two downloads of the same site would each keep
   their own pace and together send twice it.

   A site sets `Site.requestGapMs` and requests to it start no closer
   together than that. When a site answers "too many requests" the gate
   closes for as long as it asked (Retry-After), or, when it did not say,
   for 30s doubling with each refusal in a row up to five minutes. Every
   request in flight waits that out; none is sent meanwhile. The gap
   doubles too (a site with none of its own starts at one request a
   second), since the pace that drew the refusal was not slow enough, and
   halves back after a long clean stretch — to the site's own, but never
   faster than two a second once the site has refused: gone back to no gap,
   twenty requests at once would only draw the refusal again.

   A site that has refused GIVE_UP times in a row with no page in between
   is left alone for half an hour, by every download — queued ones and
   automatic ones too, or a queue of the same site's novels would start
   knocking again with each one. */
object Pace {
    private const val MAX_GAP_MS = 10_000L
    private const val LEARNED_GAP_MS = 1_000L
    private const val RELAXED_FLOOR_MS = 500L
    private const val MAX_WAIT_MS = 300_000L
    private const val FIRST_UNSAID_WAIT_MS = 30_000L
    private const val CLEAN_TO_RELAX = 100
    private const val GIVE_UP = 6
    private const val GIVEN_UP_MS = 30 * 60_000L

    private class Gate(val baseGapMs: Long) {
        var gapMs = baseGapMs
        var next = 0L
        var closedUntil = 0L
        var closedAt = 0L    // when the last pause started
        var refusals = 0     // pauses since the last page the site served
        var clean = 0        // pages served since the gap last changed
        var givenUpUntil = 0L
    }

    private val gates = HashMap<String, Gate>()

    /* Monotonic, so setting the phone's clock back cannot hold a gate shut. */
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }
    internal var wallClock: () -> Long = System::currentTimeMillis

    /* For `throttled`: when a request is about to be sent. */
    fun now() = clock()

    private fun gate(key: String, baseGapMs: Long) = gates.getOrPut(key) { Gate(baseGapMs) }

    /* 0 = go now, and the slot is taken; otherwise how long to wait before
       asking again. Polled rather than reserved ahead, so a request that is
       stopped while waiting leaves no slot behind for the next run to wait
       out. */
    @Synchronized
    internal fun claim(key: String, baseGapMs: Long): Long {
        val g = gate(key, baseGapMs)
        val now = clock()
        val at = maxOf(g.next, g.closedUntil)
        if (now < at) return at - now
        g.next = now + g.gapMs
        return 0
    }

    /* Blocks until this site may be asked; false if `stop` turned true
       first, or the site has been given up on — also while waiting, since a
       request held at a closed gate would otherwise go out when it opens. */
    fun await(site: Site, stop: () -> Boolean): Boolean {
        while (true) {
            if (stop() || refusing(site)) return false
            val wait = claim(site.name, site.requestGapMs)
            if (wait == 0L) return true
            Thread.sleep(minOf(wait, 250L))
        }
    }

    /* The site answered 429/503 to a request sent at `sentAt`: the pause in
       ms if this answer started it, 0 if it belongs to one already started
       — every request in flight sees the same refusal, and one sent before
       the last pause began says nothing new about the pace since, even if
       its answer arrives after that pause ended. */
    @Synchronized
    internal fun throttled(key: String, baseGapMs: Long, retryAfter: String?, sentAt: Long): Long {
        val g = gate(key, baseGapMs)
        val now = clock()
        if (now < g.closedUntil || sentAt < g.closedAt) return 0
        val unsaid = FIRST_UNSAID_WAIT_MS shl minOf(g.refusals, 4)
        val wait = (retryAfterMs(retryAfter) ?: unsaid).coerceIn(1_000L, MAX_WAIT_MS)
        g.gapMs = maxOf(LEARNED_GAP_MS, g.gapMs * 2).coerceAtMost(MAX_GAP_MS)
        g.clean = 0
        if (++g.refusals >= GIVE_UP) g.givenUpUntil = now + GIVEN_UP_MS
        g.closedAt = now
        g.closedUntil = now + wait
        return wait
    }

    fun throttled(site: Site, retryAfter: String?, sentAt: Long): Long =
        throttled(site.name, site.requestGapMs, retryAfter, sentAt)

    /* The site served a page. A long clean run halves a gap the site's
       refusals raised. */
    @Synchronized
    internal fun served(key: String, baseGapMs: Long) {
        val g = gate(key, baseGapMs)
        g.refusals = 0
        if (g.gapMs <= maxOf(g.baseGapMs, RELAXED_FLOOR_MS) || ++g.clean < CLEAN_TO_RELAX) return
        g.clean = 0
        g.gapMs = maxOf(g.gapMs / 2, g.baseGapMs, RELAXED_FLOOR_MS)
    }

    fun served(site: Site) = served(site.name, site.requestGapMs)

    @Synchronized
    internal fun refusing(key: String, baseGapMs: Long) = clock() < gate(key, baseGapMs).givenUpUntil

    /* True once the site has refused so often in a row that nothing should
       ask it for now. */
    fun refusing(site: Site) = refusing(site.name, site.requestGapMs)

    /* How long until the site may be asked again: a pause, or a give-up. */
    @Synchronized
    fun heldFor(site: Site): Long {
        val g = gate(site.name, site.requestGapMs)
        return (maxOf(g.closedUntil, g.givenUpUntil) - clock()).coerceAtLeast(0)
    }

    /* Retry-After is either delay-seconds or an HTTP date. */
    internal fun retryAfterMs(h: String?): Long? {
        val v = h?.trim()?.ifEmpty { null } ?: return null
        v.toLongOrNull()?.let { return if (it >= 0) it * 1000 else null }
        return try {
            val at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            (at - wallClock()).coerceAtLeast(0)
        } catch (e: Exception) {
            null
        }
    }
}
