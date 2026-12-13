package dev.vtlinh.noveldownloader

/* The per-novel prefs that say where the reader is, and the "name|para"
   value the read-aloud spot is stored as. Each key is a prefix followed by
   the novel's slug.

   One list because the copies drifted: erasing a novel left lastChAt,
   ttsPosAt and the sleep-timer marks behind, so a novel added again under
   the same slug inherited a stale timestamp and stale sleep marks, and a
   Library merge dropped the sleep marks. */
object ReadingSpot {

    const val TTS_POS = "ttsPos:"
    const val TTS_POS_AT = "ttsPosAt:"
    const val TTS_PARA_TEXT = "ttsParaText:"
    const val LAST_CH = "lastCh:"
    const val LAST_CH_AT = "lastChAt:"
    const val READ_POS = "readPos:"
    const val READ_PARA_TEXT = "readParaText:"
    const val SLEEP_FROM = "sleepFrom:"
    const val SLEEP_TO = "sleepTo:"

    val PER_NOVEL: List<String> = listOf(
        TTS_POS, TTS_POS_AT, TTS_PARA_TEXT,
        LAST_CH, LAST_CH_AT,
        READ_POS, READ_PARA_TEXT,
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

    /* Split at the FIRST '|', as every reader of the value always has. A
       missing or non-numeric paragraph is paragraph 0. Chapter file names
       never hold a '|' (Extractor.sanitize turns it into '-'), so the first
       '|' is the separator. */
    fun parse(s: String?): Pair<String, Int>? {
        if (s == null) return null
        return Pair(s.substringBefore('|'), s.substringAfter('|').toIntOrNull() ?: 0)
    }
}
