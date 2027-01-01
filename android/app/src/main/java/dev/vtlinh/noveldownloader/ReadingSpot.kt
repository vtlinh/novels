package dev.vtlinh.noveldownloader

import android.content.SharedPreferences

/* The per-novel prefs that say where the reader is, and the "name|para"
   value the read-aloud spot is stored as. Each key is a prefix followed by
   the novel's slug.

   One list because the copies drifted: erasing a novel left lastChAt,
   ttsPosAt and the sleep-timer marks behind, so a novel added again under
   the same slug inherited a stale timestamp and stale sleep marks, and a
   Library merge dropped the sleep marks. */
object ReadingSpot {

    /* what the speech-edits page offers to try a rule on */
    const val LAST_SPOKEN_PARA = "lastTtsPara"

    const val TTS_POS = "ttsPos:"
    const val TTS_POS_AT = "ttsPosAt:"
    const val TTS_PARA_TEXT = "ttsParaText:"
    const val LAST_CH = "lastCh:"
    const val LAST_CH_AT = "lastChAt:"
    const val SLEEP_FROM = "sleepFrom:"
    const val SLEEP_TO = "sleepTo:"

    val PER_NOVEL: List<String> = listOf(
        TTS_POS, TTS_POS_AT, TTS_PARA_TEXT,
        LAST_CH, LAST_CH_AT,
        SLEEP_FROM, SLEEP_TO,
    )

    fun encode(name: String, para: Int): String = "$name|$para"

    /* Would saving the read-aloud spot at chapter `name`, paragraph `para`
       store what is already there? The spot is saved for every spoken
       sentence but only moves once a paragraph, and each save rewrites the
       whole preferences file — so a save that changes neither the spot nor
       the chapter it points "where I left off" at is skipped. */
    fun unchanged(storedSpot: String?, storedCh: String?, name: String, para: Int): Boolean =
        storedSpot == encode(name, para) && storedCh == name

    /* Where reading aloud stopped: the chapter, the paragraph, and that
       paragraph's text. The number alone is positional and cannot tell that it
       landed on the wrong line; the text finds the right one. */
    class Spot(val chapter: String, val para: Int, val text: String?)

    fun load(prefs: SharedPreferences, slug: String): Spot? {
        val (chapter, para) = parse(prefs.getString(TTS_POS + slug, null)) ?: return null
        return Spot(chapter, para, prefs.getString(TTS_PARA_TEXT + slug, null))
    }

    /* The chapter being spoken is also where the reader left off. */
    fun saveSpoken(prefs: SharedPreferences, slug: String, chapter: String, para: Int, text: String) {
        val spot = prefs.getString(TTS_POS + slug, null)
        if (unchanged(spot, prefs.getString(LAST_CH + slug, null), chapter, para)) return
        prefs.edit().putString(TTS_POS + slug, encode(chapter, para))
            .putLong(TTS_POS_AT + slug, System.currentTimeMillis())
            .putString(TTS_PARA_TEXT + slug, text)
            .putString(LAST_SPOKEN_PARA, text)
            .putShown(slug, chapter)
            .apply()
    }

    fun saveShown(prefs: SharedPreferences, slug: String, chapter: String) =
        prefs.edit().putShown(slug, chapter).apply()

    private fun SharedPreferences.Editor.putShown(slug: String, chapter: String) =
        putString(LAST_CH + slug, chapter).putLong(LAST_CH_AT + slug, System.currentTimeMillis())

    fun forget(prefs: SharedPreferences, slug: String) {
        val e = prefs.edit()
        for (key in PER_NOVEL) e.remove(key + slug)
        e.apply()
    }

    /* The chapter to go on from: the one read aloud last or the one last shown
       on the page, whichever is more recent. Always taking the first threw an
       evening of scroll-reading away for a spot from days earlier. Always
       taking the second is no better: reading aloud keeps the spoken line a
       fifth down the page, so a pause early in a chapter leaves the previous
       one at the top. */
    fun latest(spoken: String?, spokenAt: Long, shown: String?, shownAt: Long): String? = when {
        spoken.isNullOrEmpty() -> shown
        shown == null || shownAt <= spokenAt -> spoken
        else -> shown
    }

    fun latest(prefs: SharedPreferences, slug: String): String? = latest(
        spoken = load(prefs, slug)?.chapter,
        spokenAt = prefs.getLong(TTS_POS_AT + slug, 0L),
        shown = prefs.getString(LAST_CH + slug, null),
        shownAt = prefs.getLong(LAST_CH_AT + slug, 0L),
    )

    /* Split at the FIRST '|', as every reader of the value always has. A
       missing or non-numeric paragraph is paragraph 0. Chapter file names
       never hold a '|' (Extractor.sanitize turns it into '-'), so the first
       '|' is the separator. */
    fun parse(s: String?): Pair<String, Int>? {
        if (s == null) return null
        return Pair(s.substringBefore('|'), s.substringAfter('|').toIntOrNull() ?: 0)
    }
}
