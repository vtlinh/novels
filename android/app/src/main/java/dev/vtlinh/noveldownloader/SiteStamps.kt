package dev.vtlinh.noveldownloader

import java.text.Normalizer

/* The name of another novel website, stamped into the middle of a chapter by
   the site the text was copied from, and disguised so that searching for the
   name does not find it:

     …decrease near zero. pan,d a-n0vel,c-o-m Ren pushed Isolde aside…
     pᴀɴᴅᴀ ɴ0ᴠᴇʟ
     …planted in her by the organization. 𝐧𝑜𝑽ℯ𝑳𝓃𝑒xt.𝕔𝚘𝔪
     seaʀᴄh thё Nôvel(F)ire.nёt website on Google to access chapters of…

   The disguise is never the same twice, so the spelling is not what is
   matched. Each line is read as the plain letters it looks like, with
   everything between them skipped, and the names are looked for in that.

   The page shows a stamp dimmed, the voice skips it, and a translation is
   asked for without it. The saved file keeps it. A sentence taken for a stamp
   would be missing from a translation that was paid for, and nobody would
   notice, so ordinary words that happen to spell a name have to stay: "a
   panda novel", "the novel; next". Words set apart where the name itself has a word break
   are never enough. It has to be written as one word, be disguised, or run
   straight on into ".com". */
object SiteStamps {

    /* Names seen in chapters, a space at each word break. */
    private val NAMES = listOf("panda novel", "novel next", "novel fire")

    private val TLDS = listOf("com", "net", "org")
    private val TLD = TLDS.joinToString("|", "(?:", ")")

    /* Sentences seen around a name, spelled without their spaces. */
    private const val BEFORE = "(?:searchthe)?"
    private const val AFTER =
        "(?:websiteongoogletoaccesschaptersofnovelsearlyandinthehighestquality)?"

    private class Shape(name: String) {
        private val solid = orUnknown(name.replace(" ", ""))
        private val tld = TLDS.joinToString("|", "(?:", ")") { orUnknown(it) }
        val wordBreak = name.indexOf(' ')

        /* longest first; a shorter reading is tried when a longer one ends
           in the middle of a word */
        val forms = listOf("$BEFORE($solid)($tld)$AFTER", "$BEFORE($solid)($tld)", "($solid)")
            .map { Regex(it) }
    }

    /* each letter as itself, or as a letter not recognised */
    private fun orUnknown(word: String) = word.map { "[$it$UNKNOWN]" }.joinToString("")

    private val SHAPES = NAMES.map { Shape(it) }

    /* A name not listed above, such as fr𝐞ewebnovel.𝐜om: one unbroken word
       with "novel" in it, ending like a web address. */
    private val ANY_SITE_RE = Regex("[a-z]*novel[a-z]*($TLD)")

    /* The end of an address whose name went on another line. Only straight
       after a single dot: "Cơm." (rice) is a whole line of Vietnamese, and
       reads as "com" once its accents are off. */
    private val LONE_TLD_RE = Regex(TLD)
    private val ONE_DOT_RE = Regex("\\s*\\.[^.\\s]+\\s*")

    private val TOKEN_RE = Regex("\\S+")

    /* What Unicode does not itself reduce to the letter it looks like. */
    private val LOOKALIKES: Map<Char, Char> = buildMap {
        fun add(from: String, to: String) = from.forEachIndexed { i, c -> put(c, to[i]) }
        add("ɑɡıɩɛǀ", "agiiel")
        /* Cyrillic, Greek, then Armenian. Left out are those drawn for more
           than one letter, such as υ for both u and v: not recognised, they
           pass for either. */
        add("авсԁеһіјкӏмопԛрѕтхуѵԝ", "abcdehijklmonqpstxyvw")
        add("αεηικνορτχως", "aenikvoptxwc")
        add("օո", "on")
        add("013457@$", "oleastas")
    }

    /* Drawn for an "l", but far more often only a divider. */
    private const val BARS = "|!¦∣│"

    /* "ƥ" is LATIN SMALL LETTER P WITH HOOK, "ɴ" is LATIN LETTER SMALL CAPITAL N */
    private val LATIN_NAME_RE =
        Regex("LATIN (?:SMALL LETTER|CAPITAL LETTER|LETTER SMALL CAPITAL) ([A-Z])(?: WITH .*)?")

    /* One line read as plain letters: `text[k]` stands for the characters of
       the line from `start[k]` up to `end[k]`. With `bars`, a bar is an "l". */
    private class Plain(val line: String, bars: Boolean = false) {
        val text = StringBuilder()
        private val starts = IntArray(line.length)
        private val ends = IntArray(line.length)

        fun start(k: Int) = starts[k]
        fun end(k: Int) = ends[k]

        init {
            var i = 0
            while (i < line.length) {
                val cp = line.codePointAt(i)
                val next = i + Character.charCount(cp)
                val c = if (bars && line[i] in BARS) 'l' else plainLetter(cp)
                if (c != null) {
                    starts[text.length] = i
                    ends[text.length] = next
                    text.append(c)
                }
                i = next
            }
        }

        fun gap(k: Int) = line.substring(ends[k - 1], starts[k])

        /* Enough of it was recognised for the rest to be taken on trust. */
        fun mostlyKnown(r: IntRange) = r.count { text[it] != UNKNOWN } * 5 >= (r.last - r.first + 1) * 3

        fun anyKnown(r: IntRange) = r.any { text[it] != UNKNOWN }

        /* a character that is not the letter it stands for */
        fun lookalike(from: Int, to: Int) = (from until to).any {
            line[starts[it]].lowercaseChar() !in 'a'..'z'
        }

        /* A word broken up, "pan,d", "p anda", "c-o-m", or with a capital in
           the middle of it, "nOvel". Not where the name has its own word
           break: anything can stand there in an ordinary sentence. */
        fun brokenWord(from: Int, to: Int, wordBreak: Int = -1) = (from + 1 until to).any {
            it != wordBreak && (gap(it).isNotEmpty() ||
                line[starts[it]].isUpperCase() && line[starts[it - 1]].isLowerCase())
        }

        fun oneWord(from: Int, to: Int) = (from + 1 until to).all { gap(it).isEmpty() }

        /* neither end is in the middle of a longer word */
        fun standsAlone(from: Int, to: Int): Boolean {
            val before = starts[from]
            val after = ends[to - 1]
            return (before == 0 || !Character.isLetterOrDigit(line.codePointBefore(before))) &&
                (after == line.length || !Character.isLetterOrDigit(line.codePointAt(after)))
        }
    }

    private fun plainLetter(cp: Int): Char? {
        if (cp < 128) {
            val c = cp.toChar().lowercaseChar()
            return if (c in 'a'..'z') c else LOOKALIKES[c] ?: OTHER_DIGIT.takeIf { c.isDigit() }
        }
        if (!Character.isLetterOrDigit(cp) && Character.getType(cp) != Character.OTHER_SYMBOL.toInt()) {
            return null
        }
        /* bold, script, full-width and circled letters become plain ones, and
           accents come off */
        val c = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFKD)
            .filter { it.category != CharCategory.NON_SPACING_MARK }
            .singleOrNull()?.lowercaseChar() ?: return UNKNOWN
        return if (c in 'a'..'z') c else LOOKALIKES[c] ?: latinBase(c) ?: UNKNOWN
    }

    /* The letter a hook, stroke or tail was added to, or that was drawn as a
       small capital. Unicode says so only in the character's name. */
    private fun latinBase(c: Char): Char? {
        if (Character.UnicodeScript.of(c.code) != Character.UnicodeScript.LATIN) return null
        val name = Character.getName(c.code) ?: return null
        return LATIN_NAME_RE.matchEntire(name)?.groupValues?.get(1)?.first()?.lowercaseChar()
    }

    /* A letter whose look is not known here. There will always be another, so
       in a name it stands for any letter, as long as most are recognised. */
    private const val UNKNOWN = '#'

    /* a digit that is no letter: it ends any name */
    private const val OTHER_DIGIT = '0'

    /* Where the stamps are in a text. */
    fun ranges(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = 0
        for (line in text.split('\n')) {
            for (r in inLine(line)) out.add(start + r.first..start + r.last)
            start += line.length + 1
        }
        return out
    }

    /* The text without its stamps, nor the lines they had to themselves. A
       line with no stamp comes back exactly as it was. */
    fun strip(text: String): String = text.split('\n').mapNotNull { line ->
        /* from the end, so the positions before a cut still hold */
        val left = inLine(line).sortedByDescending { it.first }.fold(line, ::cut)
        left.takeIf { it.isNotEmpty() || line.isEmpty() }
    }.joinToString("\n")

    private fun inLine(line: String): List<IntRange> {
        val plain = Plain(line)
        if (isLoneTld(plain)) return listOf(line.indices)
        val found = stamps(plain)
        val barred = if (line.any { it in BARS }) stamps(Plain(line, bars = true)) else emptyList()
        return (found + barred.filter { r -> found.none { it.overlaps(r) } }).map { withFullStop(line, it) }
    }

    private fun IntRange.overlaps(o: IntRange) = first <= o.last && o.first <= last

    /* The full stop that ended the stamp, not the sentence before it, goes
       with the stamp. */
    private fun withFullStop(line: String, r: IntRange): IntRange {
        if (line.getOrNull(r.last + 1) != '.') return r
        val before = line.substring(0, r.first).trimEnd()
        return if (before.isEmpty() || before.last() in ENDS_SENTENCE) r.first..r.last + 1 else r
    }

    private fun isLoneTld(p: Plain): Boolean =
        LONE_TLD_RE.matches(p.text) && ONE_DOT_RE.matches(p.line)

    private fun stamps(p: Plain): List<IntRange> {
        val found = ArrayList<IntRange>()
        fun add(r: IntRange) {
            if (found.none { it.overlaps(r) }) found.add(r)
        }
        for (shape in SHAPES) for (form in shape.forms) for (m in form.findAll(p.text)) {
            if (isStamp(p, m, shape.wordBreak)) add(p.start(m.range.first) until p.end(m.range.last))
        }
        for (token in TOKEN_RE.findAll(p.line)) {
            val word = Plain(token.value)
            val tld = ANY_SITE_RE.matchEntire(word.text)?.groups?.get(1)?.range?.first ?: continue
            if ('.' in word.gap(tld) && word.lookalike(0, word.text.length)) {
                val at = token.range.first
                add(at + word.start(0) until at + word.end(word.text.length - 1))
            }
        }
        return found
    }

    private fun isStamp(p: Plain, m: MatchResult, wordBreak: Int): Boolean {
        val name = m.groups[1]!!.range
        val nameEnd = name.last + 1
        if (!p.standsAlone(m.range.first, m.range.last + 1)) return false
        val tld = m.groups.drop(2).firstOrNull()?.range
        if (!p.mostlyKnown(name) || tld != null && !p.anyKnown(tld)) return false
        val tldDisguised = tld != null &&
            (p.lookalike(tld.first, tld.last + 1) || p.brokenWord(tld.first, tld.last + 1))
        if (p.oneWord(name.first, nameEnd) || p.lookalike(name.first, nameEnd) ||
            p.brokenWord(name.first, nameEnd, name.first + wordBreak)
        ) {
            /* "…pandanovel. Net profit": of the endings, only this one is
               also a word, so after a space it is left alone */
            return tld == null || tldDisguised || p.text.substring(tld) != "net" ||
                p.gap(tld.first).none(Char::isWhitespace)
        }
        /* two ordinary words, so only the ending can give them away */
        return tld != null && (tldDisguised || p.gap(tld.first) in setOf("", ".", "·"))
    }

    private const val ENDS_SENTENCE = ".!?…\"”’"

    /* Takes `r` out and closes the gap it leaves. */
    private fun cut(line: String, r: IntRange): String {
        val before = line.substring(0, r.first).trimEnd()
        val after = line.substring(r.last + 1).trimStart()
        val tight = before.isEmpty() || after.isEmpty() ||
            before.last() in "([“‘" || after[0] in ",.!?;:)]”’"
        return if (tight) before + after else "$before $after"
    }
}
