package dev.vtlinh.noveldownloader

/* Which readers stay open when a novel is opened.

   THE DEFECT. There was only ever one reader, and opening any novel reused or
   replaced it — so looking at another novel stopped the one being read aloud.

   The reader holding TTS now stays until something else is played. Any other
   reader is only a page someone was looking at, and gives way as before, so
   there are never more than two. */
object ReaderStack {

    /* A reader still open. holdsTts: reading aloud, or paused with its
       notification still up — a headset press must be able to resume it. */
    data class Open(val slug: String?, val holdsTts: Boolean)

    /* close: positions in the list of open readers. reuse: bring the reader
       already showing this novel forward rather than build another. */
    data class Plan(val close: List<Int>, val reuse: Boolean)

    /* Reuse only when it leaves that reader as the only one. The system is
       asked for "the reader", not for one of them, so with two open it could
       hand this novel to the one reading the other aloud. */
    fun plan(open: List<Open>, slug: String?): Plan {
        val holder = open.indexOfFirst { it.holdsTts }
        val target = open.indexOfFirst { it.slug == slug }
        val reuse = target >= 0 && (holder < 0 || holder == target)
        val keep = if (reuse) target else holder
        return Plan(open.indices.filter { it != keep }, reuse)
    }
}
