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
        var p = Regex.escape(pattern)
        if (wholeWord) p = "\\b(?:$p)\\b"
        return p
    }

    private val WS = Regex("\\s+")

    /* The same rewrite the reader hands to the engine: all-caps folded
       when the Reading setting is on, trailing space so end-anchored
       rules fire, one bad rule skipped, whitespace collapsed. When
       sayNumbers is on, a round thousand on either side of "over" is
       then said in words — see sayRoundOver. The reader turns that off
       for a Vietnamese chapter. */
    fun apply(
        rules: List<Pair<Regex, String>>,
        text: String,
        foldCaps: Boolean = FOLD_ALL_CAPS_DEFAULT,
        sayNumbers: Boolean = true,
    ): String {
        var s = "${if (foldCaps) foldAllCaps(text) else text} "
        for ((re, rep) in rules) {
            s = try { re.replace(s, rep) } catch (e: Exception) { s }
        }
        val spoken = WS.replace(s, " ").trim()
        return if (sayNumbers) sayRoundOver(spoken) else spoken
    }

    /* Google reads the second 8000 in "8000 over 8000" as "eight oh oh
       oh" — the first number as a count, the one after "over" as digits,
       with each 0 said "oh". The same number written in words is "eight
       thousand" both times. Only a whole multiple of a thousand on either
       side of "over" is rewritten; "3 over 4", a year, and "over 8000
       miles" stay as they are. A decimal stays too ("3.5 over 8000"
       keeps the 3.5). */
    private val NUM_TOKEN = """(?:\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?)"""
    private val OVER_PAIR = Regex(
        """(?<![\p{L}\d.])($NUM_TOKEN)\s+(over)\s+($NUM_TOKEN)(?![\p{L}\d])""",
        RegexOption.IGNORE_CASE,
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

    fun sayRoundOver(text: String): String =
        OVER_PAIR.replace(text) { m ->
            val left = spellThousands(m.groupValues[1])
            val right = spellThousands(m.groupValues[3])
            if (left == null && right == null) m.value
            else "${left ?: m.groupValues[1]} ${m.groupValues[2]} ${right ?: m.groupValues[3]}"
        }

    /* null keeps the token. Not a whole multiple of 1,000, a decimal, a
       leading zero, or a number that does not fit in a Long. */
    private fun spellThousands(token: String): String? {
        if ('.' in token) return null
        val digits = token.replace(",", "")
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
        if (digits.length > 1 && digits[0] == '0') return null
        val n = digits.toLongOrNull() ?: return null
        if (n < 1000 || n % 1000L != 0L) return null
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
