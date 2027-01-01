package dev.vtlinh.noveldownloader

/* Computer code a site left in a chapter: "e735528c5abb1dfc…", 160 characters
   of it after the last paragraph. What gives it away is a word longer than 15
   characters that mixes letters and digits; real words do not.

   Not shown, read aloud or translated. Unlike a website stamp (SiteStamps) it
   is not dimmed either: there is nothing in it to judge. The saved file keeps
   it. */
object CodeWords {

    /* 16 letters and digits or more with nothing between them */
    private val LONG_WORD_RE = Regex("[\\p{L}\\p{M}\\p{N}]{16,}")

    /* A word and a number stuck together once, which a story can hold: a
       count, "10000000000000000th", or a page number on a word,
       "rehabilitated202" in a captured book. Code goes back and forth. */
    private val WORD_AND_NUMBER_RE = Regex("\\d+[\\p{L}\\p{M}]+|[\\p{L}\\p{M}]+\\d+")

    /* "https://…", "me@…", "x.com/…", "x.com." */
    private val ADDRESS_RE =
        Regex("://|www\\.|@|\\.[a-z]{2,}(?:/|[^\\p{L}\\p{N}]*$)", RegexOption.IGNORE_CASE)

    private val TOKEN_RE = Regex("\\S+")

    /* The text without them, nor the lines they had to themselves. */
    fun remove(text: String): String = SiteStamps.cutOut(text, ::inLine)

    private fun inLine(line: String): List<IntRange> {
        if (line.length < 16 || line.none(Char::isDigit)) return emptyList()
        return TOKEN_RE.findAll(line).filterNot { ADDRESS_RE.containsMatchIn(it.value) }.flatMap { token ->
            LONG_WORD_RE.findAll(token.value).filter { isCode(it.value) }.map {
                val at = token.range.first + it.range.first
                SiteStamps.withFullStop(line, at until at + it.value.length)
            }
        }.toList()
    }

    /* Latin letters only: Chinese has no spaces, so a whole sentence with a
       year in it is one such "word". */
    private fun isCode(word: String): Boolean {
        val letters = word.filter(Char::isLetter)
        return letters.isNotEmpty() && word.any(Char::isDigit) &&
            letters.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN } &&
            !WORD_AND_NUMBER_RE.matches(word)
    }
}
