package dev.vtlinh.noveldownloader

/* A sentence sending the reader to another novel website, its address in
   plain sight:

     I think you should take a look at readnovelfull.me

   The whole sentence goes, not only the address: without it the rest says
   nothing. Stories name websites too, those about writers all the time, so a
   sentence is matched from its first word to its last, never by a phrase
   somewhere in it: "He said you should try webnovel.com." and "The novel was
   ranked first on Webnovel.com." stay. So does anything a character says. */
internal object SiteAds {

    /* a real capital, though the patterns below ignore case */
    private const val CAPITAL = "(?-i:[A-Z])"

    /* Lengths are bounded, a line can be a whole chapter. "novel" alone is a
       word with the next sentence stuck to it: "the novel.Me, I…". A path
       ends where such a sentence is stuck to it: "/x-12.He ran". */
    private const val ADDRESS =
        "(?:https?://)?(?!novels?\\.)[a-z0-9.-]{0,60}novel[a-z0-9-]{0,40}" +
            "\\.(?:com|net|org|me|info|co|io|cc|vip|xyz|online|site|app|top|live|club|pro|world)" +
            "(?![a-z0-9-])(?:/(?:(?!\\.$CAPITAL)[^\\s“”\"]){0,200}[^\\s“”\".,!?])?"

    /* spelled out, \w knows no "Tiên Hiệp" */
    private const val WORDS = "(?:[\\p{L}\\p{M}\\p{N}’'-]{1,30} +){0,8}?"

    private val OPENINGS = listOf(
        "(?:(?:i|we) think +)?you +(?:should|can|could|may|might|must) +(?:also +|now +)?GO_TO",
        "(?:please +|kindly +)?GO_TO",
        "(?:this|the +latest|the +newest) +(?:chapter|novel|content|story)s? +(?:is|are|has +been) +" +
            "(?:first +)?(?:updated|published|uploaded|provided|posted|hosted) +(?:by|on|at|from)",
        "(?:the +)?(?:latest|newest|more) +(?:chapters|novels)(?: +(?:at|on)|:)",
        "(?:source|updated +(?:from|by|on|at))(?: *:)?",
    ).joinToString("|", "(?:", ")").replace(
        "GO_TO",
        "(?:take +a +look +at|look +at|check +out|visit|go +to|head +(?:over +)?to|follow|try|" +
            "(?:continue +reading|read|find|search|enjoy) +$WORDS(?:at|on|from))",
    )

    /* what may still follow the address: "for the best reading experience" */
    private const val PURPOSE = "(?: +(?:for|to) +[^.,;:!?“”\"]{1,80})?"

    /* Its own full stop or the end of the line. Not the one of "Mr. Smith",
       nor dots the sentence goes on after: "novelhub.com... she began". */
    private const val SENTENCE_END =
        "(?: *(?<! (?:mr|ms|dr|st))(?<! mrs)[.!?…]+(?=\\s|$|[“\"]|$CAPITAL)(?!\\s+(?-i:\\p{Ll}))| *$)"

    /* From where a sentence starts, which can be straight after the last one,
       "…him.”I think…", to where it ends. One that goes on after the
       address ("… novelhub.com while it lasts, she said.") is left alone,
       never cut in two. */
    private val AD_RE = Regex(
        "(?:^|(?<=[.!?…”\"’)\\]]))\\s*($OPENINGS +$ADDRESS$PURPOSE$SENTENCE_END)(?!\\s*[”’」』'\"])",
        RegexOption.IGNORE_CASE,
    )

    private val ONLY_ADDRESS_RE = Regex("\\s*$ADDRESS[\\s.]*", RegexOption.IGNORE_CASE)

    fun inLine(line: String): List<IntRange> {
        if (!line.contains('.')) return emptyList()
        val shown = Shown(line)
        if (!shown.text.contains("novel", ignoreCase = true)) return emptyList()
        if (ONLY_ADDRESS_RE.matches(shown.text)) return listOf(line.indices)
        return AD_RE.findAll(shown.text).map { it.groups[1]!!.range }
            .filterNot { isSpeech(shown.text.substring(0, it.first)) }
            .map(shown::inLine).toList()
    }

    /* A quotation still open at the end of `before`. A single quote closes
       with the sign an apostrophe is written with, so one that opened at all
       counts. */
    private fun isSpeech(before: String): Boolean =
        listOf('“' to '”', '「' to '」', '『' to '』').any { (open, close) ->
            before.count { it == open } > before.count { it == close }
        } ||
            before.count { it == '"' } % 2 == 1 ||
            '‘' in before

    /* The line without the characters nobody sees, which would break up an
       address without a trace on the page, and where each one left stood. */
    private class Shown(line: String) {
        private val from = line.indices.filter { line[it].category != CharCategory.FORMAT }
        val text = from.map { line[it] }.joinToString("")
        fun inLine(r: IntRange) = from[r.first]..from[r.last]
    }
}
