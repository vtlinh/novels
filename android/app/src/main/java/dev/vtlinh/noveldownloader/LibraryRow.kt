package dev.vtlinh.noveldownloader

/* What one Library row shows, decided apart from the views that draw it:
   which pill or button sits on the right, and whether the chapter count line
   appears. The rules used to live inside the row's view construction, where
   nothing could test them, and the status check re-stated one of them by
   hand. */
object LibraryRow {

    enum class Tag { READ, COMPLETE, UP_TO_DATE, DOWNLOADING, QUEUED, DOWNLOAD, NONE }

    /* Everything a row draws. Two rows with equal Models look the same, so a
       row whose Model did not change keeps its views. */
    data class Model(
        val slug: String,
        val title: String,
        val rating: Int,
        val author: String,
        /* "12/40 chapters" and the like; null when the row shows no count */
        val countLine: String?,
        val tag: Tag,
        val unread: Boolean,
        /* the cover file's lastModified() and length() — 0 when there is no
           cover — so a cover that arrives or is fetched again redraws */
        val coverStamp: Long,
        val coverSize: Long,
    )

    /* The site has finished it and exactly its chapters are here: nothing to
       download, nothing a check would change but the chapter order. Every
       site chapter on disk with none over — MORE files than the site lists
       means something is off, and the fix is a download: it re-fetches the
       novel and clears whatever is surplus. Counting that as settled hides
       the only button that can fix it. */
    fun settled(complete: Boolean, total: Int, local: Int): Boolean =
        complete && total > 0 && local == total

    /* "complete" is the story being finished (the site said so, or the user
       marked it) — it says nothing about how much of it is here. Only call a
       novel done when both are true, or a finished novel missing chapters
       shows a Complete tag, hides its counts, and offers no way to fetch the
       rest.

       A hand mark on a novel no check has counted yet is taken at its word —
       there is no site total to measure it against, and without this the
       mark changed nothing on screen. */
    fun done(complete: Boolean, markedComplete: Boolean, total: Int, local: Int): Boolean =
        settled(complete, total, local) || (markedComplete && total <= 0 && local > 0)

    fun tag(
        read: Boolean,
        complete: Boolean,
        markedComplete: Boolean,
        total: Int,
        local: Int,
        url: String,
        active: Boolean,
        queued: Boolean,
    ): Tag = when {
        read -> Tag.READ
        done(complete, markedComplete, total, local) -> Tag.COMPLETE
        /* checked, still-ongoing novel with every site chapter on disk (and
           none over): nothing to download until the site adds more */
        !complete && total > 0 && local == total -> Tag.UP_TO_DATE
        /* only a novel with a site to fetch from. Already downloading (or
           waiting its turn) → say so and go dead, so a second job can't be
           started for the same novel. */
        url.isNotEmpty() && !ImportedBook.fromFile(url) -> when {
            active -> Tag.DOWNLOADING
            queued -> Tag.QUEUED
            else -> Tag.DOWNLOAD
        }
        else -> Tag.NONE
    }

    /* The name a novel goes by: its English title once there is one. */
    fun title(store: DownloadStore, folder: String, rec: NovelRec): String = Extractor.stripAuthor(
        store.getTitle(folder, rec.slug) ?: rec.title.ifEmpty { rec.slug },
        rec.author,
    )

    /* "on-disk / site-total" — total is filled in by downloads and Check
       status. Hidden on a done novel. "up to date" is a tag on the right,
       not inline — same shape as COMPLETE, different colour. */
    fun countLine(done: Boolean, total: Int, local: Int, url: String): String? {
        if (done) return null
        val count = if (total > 0) "$local/$total chapters" else "$local chapter(s)"
        return if (url.isEmpty()) "$count — tap Check status to locate" else count
    }
}
