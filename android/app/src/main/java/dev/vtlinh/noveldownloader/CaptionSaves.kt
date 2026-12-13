package dev.vtlinh.noveldownloader

/* Which chapters had a new picture saved since a caption-look pass
   began.

   A pass decides a chapter's entry, asks Slack for seconds, then
   marks it. A new picture saved for that chapter in between
   (forgetCaptionLooks, which then finds nothing to forget) usually
   keeps the old file name, so the mark recorded the new picture as
   looked without anyone looking. So each save is counted, and the
   mark leaves out a chapter saved after its pass began. In memory
   only: a process restart ends every pass too.

   Not thread-safe: the owner guards every call. */
class CaptionSaves {
    private var count = 0L
    private val savedAt = HashMap<Pair<String, String>, Long>()

    /* Counts a save of a new picture for `chapter` and stamps it. */
    fun recordSave(slug: String, chapter: String) {
        savedAt[slug to chapter] = ++count
    }

    /* The saves so far; a pass takes this when it begins. */
    fun count(): Long = count

    fun savedAfter(slug: String, chapter: String, since: Long): Boolean =
        (savedAt[slug to chapter] ?: 0L) > since
}
