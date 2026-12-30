package dev.vtlinh.noveldownloader

/* A sentence sending the reader to another novel website, its address in
   plain sight:

     I think you should take a look at readnovelfull.me

   The whole sentence goes, not only the address: without it the rest says
   nothing. An address alone proves little, since a story can name a website
   too. The sentence also has to speak to the reader, and not be something a
   character says. "I posted it on Webnovel.com in 2019." stays. */
object SiteAds {

    private val ADDRESS_RE = Regex(
        "(?:https?://)?(?:[a-z0-9-]+\\.)*[a-z0-9-]*novel[a-z0-9-]*" +
            "\\.(?:com|net|org|me|info|co|io|cc|vip|xyz|online|site|app|top|live|club|pro|world)" +
            "(?![a-z0-9-])(?:/\\S*)?",
        RegexOption.IGNORE_CASE,
    )

    /* what an advert opens with */
    private val ORDER_RE = Regex(
        "\\W*(?:please |kindly |for (?:more|the latest|faster|free)\\b.*\\b)?" +
            "(?:visit|check out|read|search|go to|find|follow|support|take a look|look at|" +
            "head (?:over )?to|continue reading|enjoy|download|discover|source\\b|updated (?:from|by|on|at))\\b.*",
        RegexOption.IGNORE_CASE,
    )

    /* or what it says to the reader anywhere */
    private val TO_READER_RE = Regex(
        "\\byou (?:should|can|could|may|might|must|will|want)\\b|\\byour favou?rite\\b|" +
            "\\b(?:this|the) (?:chapter|novel|content|story) (?:is|was|has been)\\b|" +
            "\\b(?:latest|newest|more|next|full) (?:chapters?|novels?|episodes?|updates?)\\b",
        RegexOption.IGNORE_CASE,
    )

    /* Where the sentence before ends. A copied advert is often glued straight
       onto it: "…him.”I think you should…" */
    private val BREAK_RE = Regex("[.!?…]+[\"”’)\\]]*\\s+|[.!?…](?=[A-Z])|”\\s*")
    private val END_RE = Regex("[.!?…]+(?=\\s|$)|(?=\\s*[“\"])")

    fun inLine(line: String): List<IntRange> {
        if (!line.contains('.')) return emptyList()
        val shown = Shown(line)
        val out = ArrayList<IntRange>()
        for (address in ADDRESS_RE.findAll(shown.text)) {
            val r = sentenceAround(shown.text, address.range) ?: continue
            val at = shown.at(r)
            if (out.none { it.first <= at.last && at.first <= it.last }) out.add(at)
        }
        return out
    }

    private fun sentenceAround(text: String, address: IntRange): IntRange? {
        val before = text.substring(0, address.first)
        val from = BREAK_RE.findAll(before).lastOrNull()?.let { it.range.last + 1 } ?: 0
        if (isSpeech(text.substring(0, from)) || text.substring(from, address.first).any { it in QUOTES }) return null
        /* a full stop right after the address was read as a part of its path */
        val last = address.first + text.substring(address).trimEnd('.', ',', '!', '?').length
        val to = END_RE.find(text, last)?.let { it.range.last + 1 } ?: text.length
        val sentence = text.substring(from, to)
        val alone = text.trim(' ', '.') == text.substring(address).trim(' ', '.')
        val advert = alone || ORDER_RE.matches(sentence) || TO_READER_RE.containsMatchIn(sentence)
        return (from until to).takeIf { advert }
    }

    private const val QUOTES = "“”\""

    /* a quotation still open at the end of `before` */
    private fun isSpeech(before: String): Boolean =
        before.count { it == '“' } > before.count { it == '”' } || before.count { it == '"' } % 2 == 1

    /* The line without the characters nobody sees, which would break up an
       address without a trace on the page, and where each one left stood. */
    private class Shown(line: String) {
        private val from = line.indices.filter { line[it].category != CharCategory.FORMAT }
        val text = from.map { line[it] }.joinToString("")
        fun at(r: IntRange) = from[r.first]..from[r.last]
    }
}
