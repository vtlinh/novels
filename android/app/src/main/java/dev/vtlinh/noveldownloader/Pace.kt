package dev.vtlinh.noveldownloader

import kotlinx.coroutines.delay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/* One gate per site, shared by every request the app sends it: a download,
   the listing pages of another, a status sweep running three novels wide.
   A site's limit is the site's, not a novel's: per engine would not do —
   two downloads of the same site would each keep their own pace and
   together send twice it, and each would ramp back up on its own.

   A site sets `Site.requestGapMs` and requests to it start no closer
   together than that. When a site answers "too many requests" (429) or
   "unavailable" (503), the gate closes for as long as it asked
   (Retry-After), or, when it did not say, for 30s doubling with each
   refusal in a row up to an hour: a long wait costs only time, asking again
   too soon is what keeps the refusals coming. Every request waits that out;
   none is sent meanwhile. Only a page the site serves starts the count of
   refusals in a row over — not a new download, or a queue of the same
   site's novels would start knocking every thirty seconds again.

   The refusal also slows what follows: requests start no closer than a
   gap that doubles (a site with none of its own starts at one a second),
   and no more than two are out at once. Every 50 pages served clean, the
   gap halves (back to the site's own once half would fall below it or
   below a tenth of a second) and the number allowed out at once doubles
   (no limit again past 64) — so the return to full speed is a ramp, not
   one burst that draws the refusal again. */
object Pace {
    private const val MAX_GAP_MS = 10_000L
    private const val LEARNED_GAP_MS = 1_000L
    private const val SNAP_TO_BASE_MS = 100L
    private const val MAX_WAIT_MS = 60 * 60_000L
    private const val FIRST_UNSAID_WAIT_MS = 30_000L
    private const val CLEAN_TO_RELAX = 50
    private const val FIRST_LIMIT = 2
    private const val MAX_LIMIT = 64

    private class Gate(val baseGapMs: Long) {
        var gapMs = baseGapMs
        var next = 0L
        var closedUntil = 0L
        var closedAt = 0L    // when the last pause started
        var refusals = 0     // pauses since the last page the site served
        var clean = 0        // pages served since the pace last changed
        var limit = 0        // requests allowed out at once; 0 = no limit
        var inFlight = 0
    }

    private val gates = HashMap<String, Gate>()

    /* Monotonic, so setting the phone's clock back cannot hold a gate shut;
       and counting deep sleep, so a half hour asleep is a half hour waited. */
    internal var clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    internal var wallClock: () -> Long = System::currentTimeMillis

    /* For `throttled`: when a request is about to be sent. */
    fun now() = clock()

    private fun gate(key: String, baseGapMs: Long) = gates.getOrPut(key) { Gate(baseGapMs) }

    /* 0 = go now, and the slot is taken (give it back with `release`);
       otherwise how long to wait before asking again. Polled rather than
       reserved ahead, so a request that is stopped while waiting leaves no
       slot behind for the next run to wait out. */
    @Synchronized
    internal fun claim(key: String, baseGapMs: Long): Long {
        val g = gate(key, baseGapMs)
        val now = clock()
        val at = maxOf(g.next, g.closedUntil)
        if (now < at) return at - now
        if (g.limit > 0 && g.inFlight >= g.limit) return 50
        g.next = now + g.gapMs
        g.inFlight++
        return 0
    }

    /* The request `claim` let out has its answer. */
    @Synchronized
    internal fun release(key: String, baseGapMs: Long) {
        val g = gate(key, baseGapMs)
        g.inFlight = (g.inFlight - 1).coerceAtLeast(0)
    }

    fun release(site: Site) = release(site.name, site.requestGapMs)

    /* Waits until this site may be asked; false if `stop` turned true
       first. True means a slot is taken: `release` it once answered.
       Suspends rather than sleeps: a pause can last an hour, and every
       chapter waiting one out on a thread of its own left none for the rest
       of the app. */
    suspend fun await(site: Site, stop: () -> Boolean): Boolean {
        while (true) {
            if (stop()) return false
            val wait = claim(site.name, site.requestGapMs)
            if (wait == 0L) return true
            delay(minOf(wait, 250L))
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
        val unsaid = FIRST_UNSAID_WAIT_MS shl minOf(g.refusals, 7)
        val wait = (retryAfterMs(retryAfter) ?: unsaid).coerceIn(1_000L, MAX_WAIT_MS)
        g.gapMs = maxOf(LEARNED_GAP_MS, g.gapMs * 2).coerceAtMost(maxOf(MAX_GAP_MS, baseGapMs))
        g.limit = FIRST_LIMIT
        g.clean = 0
        g.refusals++
        g.closedAt = now
        g.closedUntil = now + wait
        return wait
    }

    fun throttled(site: Site, retryAfter: String?, sentAt: Long): Long =
        throttled(site.name, site.requestGapMs, retryAfter, sentAt)

    /* The site served a page. Each clean run of them takes one step of the
       ramp back to the site's own pace. */
    @Synchronized
    internal fun served(key: String, baseGapMs: Long) {
        val g = gate(key, baseGapMs)
        g.refusals = 0
        val slowed = g.gapMs > g.baseGapMs || g.limit > 0
        if (!slowed || ++g.clean < CLEAN_TO_RELAX) return
        g.clean = 0
        val half = g.gapMs / 2
        g.gapMs = if (half < maxOf(g.baseGapMs, SNAP_TO_BASE_MS)) g.baseGapMs else half
        g.limit = if (g.limit == 0 || g.limit * 2 > MAX_LIMIT) 0 else g.limit * 2
    }

    fun served(site: Site) = served(site.name, site.requestGapMs)

    /* How long until the site may be asked again. */
    @Synchronized
    fun heldFor(site: Site): Long {
        val g = gate(site.name, site.requestGapMs)
        return (g.closedUntil - clock()).coerceAtLeast(0)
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
