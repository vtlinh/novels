package dev.vtlinh.noveldownloader

/* Which chapter the novel page should land on. */
object ChapterListFocus {

    /* The reader passes the chapter TTS is saying (or the one on screen if
       TTS never started). Prefs are the fallback for every other way into
       this screen. The extra wins: lastCh is the viewport top, and while
       listening that sits a fifth of a page above the spoken line — so
       prefs alone can name the previous chapter. */
    fun currentName(fromReader: String?, fromPrefs: String?): String? =
        fromReader?.takeIf { it.isNotEmpty() } ?: fromPrefs?.takeIf { it.isNotEmpty() }

    /* Exact filename first; then the same chapter under a title suffix.
       An exact miss used to leave current at -1 and open the list at
       the start of the novel. */
    fun indexIn(ordered: List<String>, name: String?): Int {
        if (name.isNullOrEmpty()) return -1
        val exact = ordered.indexOf(name)
        if (exact >= 0) return exact
        return ordered.indexOfFirst { ChapterName.same(it, name) }
    }

    /* A novel nobody has opened in the reader yet lands on its details,
       not on a list with no current chapter. ≡ from the reader names a
       chapter and always wants the list. */
    fun opensOnInfo(fromReader: String?, resume: String?): Boolean =
        fromReader.isNullOrEmpty() && resume.isNullOrEmpty()

    /* The first chapter is where a fresh start goes anyway, so it is
       not named. */
    fun continueLabel(current: String?): String =
        if (current.isNullOrEmpty()) "Start reading" else "Continue · $current"
}
