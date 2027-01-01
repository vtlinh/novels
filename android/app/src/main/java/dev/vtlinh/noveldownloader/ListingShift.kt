package dev.vtlinh.noveldownloader

/* Telling how a novel's listing changed while the reader had it open. The
   reader's place, the drawer and the loaded chapters are all positions in the
   listing it read, so a fresher one can only be taken with them moved along. */
object ListingShift {

    /* How far either side a loaded chapter is looked for. A pass that inserts
       or drops chapters moves everything after that point by the same small
       amount; anything larger is not a shift to be guessing at. */
    private const val SEARCH = 8

    /* How far the chapters a reader holds have moved, or null when nothing
       within reach lines up.

       The names cannot tell: both listings are "Chapter 1.txt".."Chapter
       N.txt", so matching those is the identity and proves nothing. The
       heading inside the file is the chapter itself. `held` is the position
       and heading of some of them (the two ends are enough), and `headingsAt`
       reads what the new listing has at a position. */
    suspend fun find(
        held: List<Pair<Int, String>>,
        headingsAt: suspend (Int) -> List<String>,
    ): Int? {
        for (d in listOf(0) + (1..SEARCH).flatMap { listOf(it, -it) }) {
            if (held.all { (at, heading) -> heading in headingsAt(at + d) }) return d
        }
        return null
    }

    /* Is `fresh` the old listing with more chapters at its end? The one change
       that leaves every position meaning what it meant. */
    fun extends(fresh: List<String>, old: List<String>): Boolean =
        fresh.size > old.size && fresh.subList(0, old.size) == old
}
