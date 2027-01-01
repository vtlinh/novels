package dev.vtlinh.noveldownloader

/* What changed between two snapshots of the log feed, so the Logs screen can
   add the new lines instead of rebuilding its whole text. The feed only ever
   appends and drops lines from its head at a cap, so the next snapshot is
   "the tail of the last one, then some new lines". */
object LogTail {

    /* How many lines at the end of `new` are new: the smallest k for which
       the rest of `new` is the tail of `old`. -1 when nothing of `old`
       carries over (the log was cleared or replaced) — the caller then
       redraws everything. An empty `old` means every line is new.

       Smallest k, not largest: a run of identical lines ("a, b, b" then
       "a, b, b, b") must read as one new "b", not three. */
    fun added(old: List<String>, new: List<String>): Int {
        if (old.isEmpty()) return new.size
        return new.indices.firstOrNull { k ->
            val kept = new.size - k
            kept <= old.size && new.subList(0, kept) == old.subList(old.size - kept, old.size)
        } ?: -1
    }
}
