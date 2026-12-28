package dev.vtlinh.noveldownloader

import java.lang.Character.UnicodeScript

/* Settings → Reading: the checkbox that leaves out of a chapter's text the
   letters neither English nor Vietnamese is written in: a name a translator
   left in Chinese, a line of the Korean original. Applied to the copy the
   reader shows and speaks; the file is never changed.

   "Neither" is judged by alphabet. Every Latin letter stays, so a borrowed
   "façade" or "Müller" is not left with a hole in it. Digits, punctuation,
   symbols and emojis belong to no alphabet and stay too. */
object ForeignLetters {

    const val HIDE_KEY = "hideForeignLetters"
    const val HIDE_DEFAULT = false

    /* Marks that are only ever part of Chinese or Japanese writing, though
       Unicode files them under no script: 〆 〼 ー and the half-width ー. */
    private const val EAST_ASIAN_MARKS = "\u3006\u303C\u30FC\uFF70"

    /* Punctuation that belongs to the foreign words when it sits between two
       of them: 你好，世界 goes as one piece. */
    private const val INNER_PUNCTUATION = "\u3001\u3002\uFF0C\uFF1A\uFF1B\uFF01\uFF1F\u00B7\u30FB"

    private const val OPENING = "([\u201C\u2018\u300A\u3008\u300C\u300E\u3010\uFF08"
    private const val CLOSING = ")]\u201D\u2019\u300B\u3009\u300D\u300F\u3011\uFF09"

    /* No space is left before these: a sentence, or a part of one, ends here. */
    private const val TIGHT = ",.!?;:$INNER_PUNCTUATION$CLOSING"

    /* The chapter without its foreign letters. Lines are kept one for one,
       emptied rather than removed: the reading spot is a count of lines, and
       has to mean the same paragraph with this on or off.

       A chapter written mostly in another alphabet comes back whole. Hiding
       it would leave an empty page. */
    fun hide(text: String): String {
        if (!hasForeign(text) || mostlyForeign(text)) return text
        val lines = text.split('\n')
        return lines.mapIndexed { i, line ->
            val kept = hideInLine(line)
            when {
                kept == line || saysSomething(kept) -> kept
                /* the first line names the chapter; a blank name is worse
                   than a foreign one */
                i == 0 -> line
                else -> ""
            }
        }.joinToString("\n")
    }

    private fun hasForeign(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            if (isForeignAt(text, i)) return true
            i += charsAt(text, i)
        }
        return false
    }

    private fun mostlyForeign(text: String): Boolean {
        var letters = 0
        var foreign = 0
        var i = 0
        while (i < text.length) {
            if (Character.isLetter(text.codePointAt(i))) {
                letters++
                if (isForeignAt(text, i)) foreign++
            }
            i += charsAt(text, i)
        }
        return foreign * 2 > letters
    }

    private fun charsAt(text: String, i: Int) = Character.charCount(text.codePointAt(i))

    private fun isForeignAt(text: String, i: Int): Boolean {
        val c = text[i]
        if (c.code < 128) return false
        if (c in EAST_ASIAN_MARKS) return true
        return when (UnicodeScript.of(text.codePointAt(i))) {
            UnicodeScript.LATIN, UnicodeScript.COMMON,
            UnicodeScript.INHERITED, UnicodeScript.UNKNOWN,
            -> false
            else -> true
        }
    }

    /* Foreign words, and the spaces around them, become one space. At the
       start or end of a sentence they become nothing. */
    private fun hideInLine(line: String): String {
        val out = StringBuilder(line.length)
        var i = 0
        while (i < line.length) {
            val end = foreignEnd(line, i)
            if (end == null) {
                out.append(line[i++])
                continue
            }
            /* a straight quote opens or closes; which one shows in what is on
               its other side */
            val quoteBefore = out.endsWith('"') &&
                (out.length == 1 || out[out.length - 2].let { it.isWhitespace() || it in OPENING })
            val quoteAfter = line.getOrNull(end) == '"' &&
                line.getOrNull(end + 1)?.isLetterOrDigit() != true
            i = end
            while (i < line.length && line[i].isWhitespace()) i++
            while (out.isNotEmpty() && out.last().isWhitespace()) out.setLength(out.length - 1)
            val starts = out.isEmpty() || quoteBefore || out.last() in OPENING
            val ends = i == line.length || quoteAfter || line[i] in TIGHT
            if (!starts && !ends) out.append(' ')
        }
        return out.toString()
    }

    /* End of the foreign words starting at `at`, or null when none do. A
       bracket or quote pair holding nothing else goes with them, so
       "Zhang San (张三)" does not become "Zhang San ()". */
    private fun foreignEnd(line: String, at: Int): Int? {
        val pair = OPENING.indexOf(line[at])
        if (pair >= 0) {
            val close = line.indexOf(CLOSING[pair], at + 1)
            if (close < 0) return null
            val inside = line.substring(at + 1, close)
            return if (hasForeign(inside) && !saysSomething(inside)) close + 1 else null
        }
        if (!isForeignAt(line, at)) return null
        var end = at
        while (true) {
            end += charsAt(line, end)
            /* an accent or joiner drawn on the letter just passed */
            while (end < line.length && isAttached(line[end])) end++
            val next = skipInner(line, end)
            if (next >= line.length || !isForeignAt(line, next)) return end
            end = next
        }
    }

    private fun skipInner(line: String, from: Int): Int {
        var i = from
        while (i < line.length && (line[i].isWhitespace() || line[i] in INNER_PUNCTUATION)) i++
        return i
    }

    private fun isAttached(c: Char) =
        c.category == CharCategory.NON_SPACING_MARK || c.category == CharCategory.FORMAT

    /* Anything the reader is left with besides spaces and punctuation: a
       word, a number, a symbol or an emoji. */
    private fun saysSomething(line: String): Boolean {
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            if (!isForeignAt(line, i) &&
                (Character.isLetterOrDigit(cp) || Character.getType(cp).toByte() in SYMBOLS)
            ) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private val SYMBOLS = setOf(
        Character.OTHER_SYMBOL, Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL,
    )
}
