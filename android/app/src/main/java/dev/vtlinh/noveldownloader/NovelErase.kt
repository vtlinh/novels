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
        "novelHot:",
        "novelRead:",
        LibraryUnread.ADDED_PREFIX,
        /* not in SlugMerge's list: the pictures it speaks of were the
           losing slug's */
        ReadPictures.SWEPT_PREFIX,
        /* so a book added again can be looked up; a miss belongs to the copy that was deleted */
        BookCover.MISS_PREFIX,
        /* a string set; the erase removes each key whole, whatever its type.
           Not in SlugMerge's list: a mark is only true for the files it was
           made for, and the merge winner may keep its own folder. Missing
           one costs one more look. */
        ChapterImages.CAPTION_LOOKED_PREFIX,
    )

    fun prefKeys(slug: String): List<String> = PREF_PREFIXES.map { it + slug }

    /* Empty when the folder is still there — the caller must leave the
       saved place and marks alone. */
    fun prefKeysIfDeleted(folderDeleted: Boolean, slug: String): List<String> =
        if (folderDeleted) prefKeys(slug) else emptyList()
}
