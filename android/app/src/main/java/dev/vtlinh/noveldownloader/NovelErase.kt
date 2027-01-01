package dev.vtlinh.noveldownloader

/* Prefs a Library erase must drop — and when.

   THE DEFECT. eraseNovel removed lastCh / ttsPos / the finished mark on
   the main thread before the folder delete ran. The failure path rolled
   the garbage set back and toasted "nothing was removed", but the listen
   spot was already gone, so Continue opened chapter 1 on a novel still
   in the library. These keys are cleared only after the folder is
   actually gone. */
object NovelErase {

    val PREF_PREFIXES = ReadingSpot.PER_NOVEL + listOf(
        ChapterImages.READ_PREFIX,
        LibraryUnread.ADDED_PREFIX,
        /* a string set too, and not in SlugMerge's list for the same reason */
        ReadPictures.ASKED_PREFIX,
        NovelCheck.HEADINGS_TRIED,
        /* so a book added again can be looked up; a miss belongs to the copy that was deleted */
        BookCover.MISS_PREFIX,
        /* a string set; the erase removes each key whole, whatever its type.
           Not in SlugMerge's list: a mark is only true for the files it was
           made for, and the merge winner may keep its own folder. Missing
           one costs one more look. */
        ChapterImages.CAPTION_LOOKED_PREFIX,
    )

    /* `stored` is every key there is: the chapters already tried for a picture
       have one each, and left behind they kept a novel added again from ever
       getting any. */
    fun prefKeys(slug: String, stored: Set<String>): List<String> =
        PREF_PREFIXES.map { it + slug } +
            listOf(ChapterImages.autoEnabledKey(slug), ChapterImages.autoEveryKey(slug), ChapterImages.autoFromKey(slug)) +
            stored.filter { it.startsWith(ChapterImages.autoTriedKey(slug, "")) }
}
