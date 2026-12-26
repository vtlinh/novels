package dev.vtlinh.noveldownloader

/* The rewrite applied to a sentence before TTS speaks it, and the quote /
   ellipsis patterns that rewrite is judged against.

   Nothing here touches Android — the engine is not in a test, and the
   defect is a pattern that let "'...Hello" through as "single quote
   dot dot dot". */
object SpeechText {

    /* Reading settings → All-caps sentences. On by default so shouted
       dialogue is spoken as ordinary text; the checkbox turns it off. */
    const val FOLD_ALL_CAPS_KEY = "ttsFoldAllCaps"
    const val FOLD_ALL_CAPS_DEFAULT = true

    /* Google TTS shouts a sentence written in full caps, and a
       case-sensitive replacement written the way the words are spoken
       never sees them. If every letter is already uppercase, fold the
       sentence to lowercase first — the on-screen text is untouched;
       only the spoken copy and the text the rules match against change.
       A sentence with no letters, a lone letter ("I.", "A."), or any
       lowercase letter is left alone. lowercase() with no locale folds
       by Locale.ROOT, same as Voices.sortKey: a Turkish default fold
       would turn I into ı. */
    fun foldAllCaps(text: String): String {
        var letters = 0
        for (c in text) {
            if (!c.isLetter()) continue
            if (c.isLowerCase()) return text
            letters++
        }
        if (letters < 2) return text
        return text.lowercase()
    }

    /* Quote marks Google TTS reads aloud as "single quote" / "quote".
       Opening ‘ and closing ’ are different characters; a rule that
       matches only the one that was typed leaves the other standing. */
    const val QUOTE_CHARS = "\\u2018\\u2019\\u201A\\u201B\\u0027\\u0060\\u00B4\\u201C\\u201D\\u201E\\u0022"

    /* A quote not inside a word. An apostrophe in don't sits between
       letters and is left alone. */
    const val STANDALONE_QUOTES = "(?<!\\w)[$QUOTE_CHARS]+(?!\\w)"

    /* Leading quotes then an ellipsis — the shape TTS reads as
       "single quote dot dot dot". The old rule was only the one-character
       … at column 0, so '...Hello and ‘…Hello both got through. */
    const val LEADING_ELLIPSIS = "^\\s*[$QUOTE_CHARS]*(\\u2026|\\.{2,})"

    /* Remaining ellipses TTS reads as "dot dot dot". Three ASCII dots or
       the single … character; two dots are left (a range, or ".." ). */
    const val ELLIPSIS = "\\u2026|\\.{3,}"

    /* Some books print an ellipsis with gaps: ". . ." or ". . . .". It is
       one mark, but each dot looked like a sentence of its own. Returns the
       end of the spaced run starting at `at`, or null when there is none.

       ReaderText keeps the run in one sentence and apply() closes the gaps;
       both ask here, so they cannot disagree about what a run is.

       A run stuck to the word after it (". . .and then") counts only when it
       has three or more groups and the last is a lone dot. "He left. ...And
       then" is a full stop and a new sentence, and "a. .5" is a number. */
    fun spacedDotsEnd(text: CharSequence, at: Int): Int? {
        /* "....." is measured from its first dot only: a contents page can
           hold hundreds. A later dot has no more groups and the same last
           one, so it could not give a run the first dot did not. */
        if (at > 0 && isDot(text[at - 1])) return null
        var i = at
        var end = at
        var groups = 0
        var lastIsLone = false
        while (true) {
            val start = i
            while (i < text.length && isDot(text[i])) i++
            if (i == start) break
            lastIsLone = i - start == 1 && text[start] == '.'
            groups++
            end = i
            while (i < text.length && isGap(text[i])) i++
        }
        if (groups < 2) return null
        val stuckToWord = end < text.length && text[end].isLetterOrDigit()
        if (stuckToWord && !(lastIsLone && groups >= 3)) return null
        return end
    }

    private fun isDot(c: Char) = c == '.' || c == '\u2026'

    /* Any space that stays on the line, the no-break one included: books
       use it to keep the dots together. */
    private fun isGap(c: Char) = c != '\n' && (c.isWhitespace() || c == '\u200B' || c == '\u2060')

    /* ". . ." as "...", so a rule written for "..." matches it. */
    fun joinSpacedDots(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val end = spacedDotsEnd(text, i)
            if (end == null) {
                out.append(text[i++])
            } else {
                out.append(text.substring(i, end).filter(::isDot))
                i = end
            }
        }
        return out.toString()
    }

    private val SINGLE_QUOTE_CHARS = setOf(
        '\'', '\u2018', '\u2019', '\u201A', '\u201B', '`', '\u00B4',
    )
    private val DOUBLE_QUOTE_CHARS = setOf('"', '\u201C', '\u201D', '\u201E')
    private val SINGLE_QUOTE_CLASS = "[\\u2018\\u2019\\u201A\\u201B\\u0027\\u0060\\u00B4]"
    private val DOUBLE_QUOTE_CLASS = "[\\u201C\\u201D\\u201E\\u0022]"

    /* A literal rule whose pattern is one quote matches every quote that
       looks like it, at a word edge. Typed ‘ did not match the closing ’,
       so the preview deleted one mark and TTS still said "single quote". */
    fun literalPattern(pattern: String, wholeWord: Boolean): String {
        if (pattern.length == 1) {
            val c = pattern[0]
            if (c in SINGLE_QUOTE_CHARS) return "(?<!\\w)$SINGLE_QUOTE_CLASS+(?!\\w)"
            if (c in DOUBLE_QUOTE_CHARS) return "(?<!\\w)$DOUBLE_QUOTE_CLASS+(?!\\w)"
        }
        /* apply() closes the gaps in the sentence, so a ". . ." copied from
           the page has to lose them too or it never matches */
        var p = Regex.escape(joinSpacedDots(pattern))
        if (wholeWord) p = "\\b(?:$p)\\b"
        return p
    }

    private val WS = Regex("\\s+")

    /* The same rewrite the reader hands to the engine: all-caps folded
       when the Reading setting is on, spaced dots joined, trailing space
       so end-anchored rules fire, one bad rule skipped, whitespace
       collapsed. When
       sayNumbers is on, a whole number Google would read as "oh oh oh"
       is then said in words — see sayCardinals. The reader turns that
       off for a Vietnamese chapter. */
    fun apply(
        rules: List<Pair<Regex, String>>,
        text: String,
        foldCaps: Boolean = FOLD_ALL_CAPS_DEFAULT,
        sayNumbers: Boolean = true,
    ): String {
        var s = "${joinSpacedDots(if (foldCaps) foldAllCaps(text) else text)} "
        for ((re, rep) in rules) {
            s = try { re.replace(s, rep) } catch (e: Exception) { s }
        }
        val spoken = WS.replace(s, " ").trim()
        return if (sayNumbers) sayCardinals(spoken) else spoken
    }

    /* Google reads 300000 as "three oh oh oh oh oh", and 8000 the same
       way once it is not the first number in the line: a round hundred,
       or any number of five digits or more, is taken as digits and each
       0 is said "oh". Written in words it is "three hundred thousand".
       A short number TTS already says as a count stays digits (30, 3.5,
       1998), and so does anything stuck to a letter (8000th). */
    private val CARDINAL = Regex(
        """(?<![\p{L}\d.])(\d{1,3}(?:,\d{3})+|\d+)(?![\p{L}\d]|,\d|\.\d)"""
    )
    private val SMALL = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen",
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
    )
    private val SCALE = arrayOf(
        "", "thousand", "million", "billion", "trillion", "quadrillion", "quintillion",
    )

    fun sayCardinals(text: String): String =
        CARDINAL.replace(text) { m -> spellMisread(m.groupValues[1]) ?: m.value }

    /* null keeps the token: under 100, a 2-to-4-digit number that is not
       a round hundred, a leading zero, or a value that does not fit in a
       Long. Five digits or more are always spoken, round or not. */
    private fun spellMisread(token: String): String? {
        val digits = token.replace(",", "")
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
        if (digits.length > 1 && digits[0] == '0') return null
        val n = digits.toLongOrNull() ?: return null
        val roundHundred = n >= 100 && n % 100L == 0L
        if (!roundHundred && digits.length < 5) return null
        return spellCardinal(n)
    }

    private fun spellBelowThousand(n: Int): String {
        if (n < 20) return SMALL[n]
        if (n < 100) {
            val tens = TENS[n / 10]
            val ones = n % 10
            /* A hyphen here is read as "minus" by some voices. */
            return if (ones == 0) tens else "$tens ${SMALL[ones]}"
        }
        val rest = n % 100
        val hundreds = "${SMALL[n / 100]} hundred"
        return if (rest == 0) hundreds else "$hundreds ${spellBelowThousand(rest)}"
    }

    private fun spellCardinal(n: Long): String {
        val parts = ArrayList<String>()
        var rest = n
        var scale = 0
        while (rest > 0 && scale < SCALE.size) {
            val chunk = (rest % 1000).toInt()
            if (chunk != 0) {
                val words = spellBelowThousand(chunk)
                parts.add(if (SCALE[scale].isEmpty()) words else "$words ${SCALE[scale]}")
            }
            rest /= 1000
            scale++
        }
        if (rest > 0 || parts.isEmpty()) return n.toString()
        return parts.asReversed().joinToString(" ")
    }

    /* The built-in punctuation silences, in the order the reader applies
       them among the English defaults. Isolated so a test can ask the
       same question the engine is asked. */
    fun punctuationRules(): List<Pair<Regex, String>> = listOf(
        Regex(LEADING_ELLIPSIS) to "",
        Regex(ELLIPSIS) to "",
        Regex(STANDALONE_QUOTES) to "",
    )
}
