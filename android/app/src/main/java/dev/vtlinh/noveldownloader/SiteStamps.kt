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
   panda novel", "the novel; next". Words set apart where the name itself has
   a word break are never enough. It has to be written as one word, be
   disguised, or run straight on into ".com".

   A whole sentence recommending such a website is one too (SiteAds), and so
   is a long word of computer code the site left in, see codeWords().

   A name may also be misspelled: "ραпdαs `novɐ| сom". That takes more proof,
   see misspelled(). */
object SiteStamps {

    /* Names seen in chapters, a space at each word break. */
    private val NAMES = listOf("panda novel", "novel next", "novel fire")

    private val TLDS = listOf("com", "net", "org")
    private val TLD = TLDS.joinToString("|", "(?:", ")")
    private val TLD_OR_UNKNOWN = TLDS.joinToString("|", "(?:", ")") { orUnknown(it) }

    /* Sentences seen around a name, spelled without their spaces. */
    private const val BEFORE = "(?:searchthe)?"
    private const val AFTER =
        "(?:websiteongoogletoaccesschaptersofnovelsearlyandinthehighestquality)?"

    private class Shape(name: String) {
        val letters = name.replace(" ", "")
        private val solid = orUnknown(letters)
        val wordBreak = name.indexOf(' ')

        /* longest first; a shorter reading is tried when a longer one ends
           in the middle of a word */
        val forms = listOf(
            "$BEFORE($solid)($TLD_OR_UNKNOWN)$AFTER", "$BEFORE($solid)($TLD_OR_UNKNOWN)", "($solid)",
        )
            .map { Regex(it) }
    }

    /* each letter as itself, or as a letter not recognised */
    private fun orUnknown(word: String) = word.map { "[$it$UNKNOWN]" }.joinToString("")

    private val TLD_HERE_RE = Regex(TLD_OR_UNKNOWN)

    private val SHAPES = NAMES.map { Shape(it) }

    /* A name not listed above, such as fr𝐞ewebnovel.𝐜om: one unbroken word
       with "novel" in it, ending like a web address. */
    private val ANY_SITE_RE = Regex("[a-z]*novel[a-z]*($TLD)")

    /* The end of an address whose name went on another line. Only straight
       after a single dot: "Cơm." (rice) is a whole line of Vietnamese, and
       reads as "com" once its accents are off. */
    private val LONE_TLD_RE = Regex(TLD)
    private val ONE_DOT_RE = Regex("\\s*\\.[^.\\s]+\\s*")

    /* The same with the story going on after it: ".cоm “Meat? Meat?…”" */
    private val LOOSE_TLD_RE = Regex("(?<!\\S)\\.[^.\\s\"“”]+")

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

    /* what ordinary writing joins two words with */
    private const val JOINERS = "-‐‑–—'’"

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
            it != wordBreak && (gap(it).isNotEmpty() || capitalInside(it))
        }

        fun oneWord(from: Int, to: Int) = (from + 1 until to).all { gap(it).isEmpty() }

        /* neither end is in the middle of a longer word */
        fun standsAlone(from: Int, to: Int) = startsWord(from) && endsWord(to)

        fun startsWord(from: Int): Boolean {
            val before = starts[from]
            return before == 0 || !inWord(line.codePointBefore(before))
        }

        fun endsWord(to: Int): Boolean {
            val after = ends[to - 1]
            return after == line.length || !inWord(line.codePointAt(after))
        }

        /* "p@nda": these two stand for letters */
        private fun inWord(cp: Int) = Character.isLetterOrDigit(cp) || cp == '@'.code || cp == '$'.code

        /* How many things here nobody writes by accident: a letter from
           another alphabet or a digit standing in for one, a mark or a capital
           inside a word. An accent is not one, Vietnamese is full of them,
           and some text keeps it as a mark of its own after the letter. Nor is a bar or "!", nor a dash or
           apostrophe: "the novel—fire!" */
        fun disguises(from: Int, to: Int) = (from until to).count {
            isStandIn(it) || it > from && (isMark(gap(it)) || capitalInside(it))
        }

        private fun isStandIn(k: Int): Boolean {
            val c = line[starts[k]]
            val base = Normalizer.normalize(c.toString(), Normalizer.Form.NFD)[0].lowercaseChar()
            return base !in 'a'..'z' && base != 'đ' && c !in BARS
        }

        private fun isMark(gap: String) =
            gap.none(Char::isWhitespace) &&
                gap.any { it !in JOINERS && it !in BARS && it.category != CharCategory.NON_SPACING_MARK }

        private fun capitalInside(k: Int) =
            gap(k).isEmpty() && line[starts[k]].isUpperCase() && line[starts[k - 1]].isLowerCase()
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
        val barred = if (line.any { it in BARS }) Plain(line, bars = true) else null
        /* the surest first: a later one must not take a piece of an earlier */
        var found = SiteAds.inLine(line).plusApart(stamps(plain))
        if (barred != null) found = found.plusApart(stamps(barred)).plusApart(misspelled(barred))
        return found.plusApart(misspelled(plain)).plusApart(unlisted(line)).plusApart(looseTlds(line))
            .plusApart(codeWords(line))
            .map { withFullStop(line, it) }
    }

    private fun IntRange.overlaps(o: IntRange) = first <= o.last && o.first <= last

    /* with those of `more` that touch nothing already there, earlier ones first */
    private fun List<IntRange>.plusApart(more: List<IntRange>): List<IntRange> =
        more.fold(this) { all, r -> if (all.any { it.overlaps(r) }) all else all.plusElement(r) }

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
        return found
    }

    /* addresses with "novel" in them that are on no list */
    private fun unlisted(line: String): List<IntRange> {
        val found = ArrayList<IntRange>()
        for (token in TOKEN_RE.findAll(line)) {
            val word = Plain(token.value)
            val tld = ANY_SITE_RE.matchEntire(word.text)?.groups?.get(1)?.range?.first ?: continue
            if ('.' in word.gap(tld) && word.lookalike(0, word.text.length)) {
                val at = token.range.first
                found.add(at + word.start(0) until at + word.end(word.text.length - 1))
            }
        }
        return found
    }

    /* Only disguised ones: "the .com boom" is ordinary writing. */
    private fun looseTlds(line: String): List<IntRange> =
        LOOSE_TLD_RE.findAll(line).mapNotNull { token ->
            val word = Plain(token.value)
            val size = word.text.length
            if (!LONE_TLD_RE.matches(word.text) || word.disguises(0, size) == 0) return@mapNotNull null
            token.range.first until token.range.first + word.end(size - 1)
        }.toList()

    /* "e735528c5abb1dfc…", 160 characters of it after the last paragraph of a
       chapter. What gives it away is a word longer than 15 characters that mixes
       letters and digits; real words do not. Latin letters only: Chinese has
       no spaces, so a whole sentence with a year in it is one such "word". */
    private fun codeWords(line: String): List<IntRange> {
        if (line.none(Char::isDigit)) return emptyList()
        return TOKEN_RE.findAll(line).filterNot { ADDRESS_RE.containsMatchIn(it.value) }.flatMap { token ->
            LONG_WORD_RE.findAll(token.value).filter { isCode(it.value) }
                .map { token.range.first + it.range.first..token.range.first + it.range.last }
        }.toList()
    }

    private fun isCode(word: String): Boolean {
        val letters = word.filter(Char::isLetter)
        return letters.isNotEmpty() && word.any(Char::isDigit) &&
            letters.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN } &&
            !WORD_AND_NUMBER_RE.matches(word)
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
            return tld == null || tldDisguised || !isWordNet(p, tld)
        }
        /* two ordinary words, so only the ending can give them away */
        return tld != null && (tldDisguised || p.gap(tld.first) in setOf("", ".", "·"))
    }

    private class Misspelling(val range: IntRange, val edits: Int, val address: Boolean)

    /* Names with a letter added, dropped or swapped: two of them when ".com"
       follows, otherwise one. What follows has to be spelled right, or the
       next word of the story, "Tom", could pass for it.

       So loose a match needs a disguise in at least two places. Ordinary
       words, "the pandas' novel", have none. The best spelled come first. */
    private fun misspelled(p: Plain): List<IntRange> {
        val found = ArrayList<Misspelling>()
        val size = p.text.length
        for (from in 0 until size) {
            if (!p.startsWord(from)) continue
            for (shape in SHAPES) for ((nameEnd, edits) in nameEnds(p, from, shape.letters)) {
                val tld = TLD_HERE_RE.matchAt(p.text, nameEnd)?.range
                if (tld != null && p.anyKnown(tld) && !isWordNet(p, tld) && p.endsWord(tld.last + 1) &&
                    p.disguises(from, tld.last + 1) >= 2
                ) {
                    found.add(Misspelling(p.start(from) until p.end(tld.last), edits, address = true))
                }
                if (edits <= 1 && p.endsWord(nameEnd) && p.disguises(from, nameEnd) >= 2) {
                    found.add(Misspelling(p.start(from) until p.end(nameEnd - 1), edits, address = false))
                }
            }
        }
        return found.sortedWith(
            compareBy({ it.edits }, { !it.address }, { it.range.last - it.range.first }),
        ).map { it.range }
    }

    /* "…pandanovel. Net profit": of the endings, only this one is also a
       word, so after a space it is left alone */
    private fun isWordNet(p: Plain, tld: IntRange): Boolean =
        p.text.substring(tld) == "net" && p.gap(tld.first).any(Char::isWhitespace)

    private const val MAX_EDITS = 2

    /* Every place a name starting at `from` could end, with how many letters
       are wrong by then: the usual edit distance, a row for each letter read.
       A wrong letter weighs as much as two not recognised, and together they
       stay under half of the name. */
    private fun nameEnds(p: Plain, from: Int, name: String): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        var row = IntArray(name.length + 1) { it }
        var unknown = 0
        for (at in from until minOf(p.text.length, from + name.length + MAX_EDITS)) {
            val c = p.text[at]
            if (c == UNKNOWN) unknown++
            val next = IntArray(name.length + 1)
            next[0] = row[0] + 1
            for (k in 1..name.length) {
                val swap = row[k - 1] + if (c == name[k - 1] || c == UNKNOWN) 0 else 1
                next[k] = minOf(swap, row[k] + 1, next[k - 1] + 1)
            }
            row = next
            if (row.min() > MAX_EDITS) break
            val edits = row[name.length]
            if (edits <= MAX_EDITS && (unknown + 2 * edits) * 2 < name.length) out.add(at + 1 to edits)
        }
        return out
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
