package dev.vtlinh.noveldownloader

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan

/* The parts of a chapter the app leaves out: website stamps, and foreign
   writing when the reader asked for that. They stay on the page, dimmed, so a
   reader can see what was taken for one and judge whether it was. Only the
   voice passes over them. The file keeps them too. */
object LeftOut {

    /* A class of its own, so these are found again among a chapter's spans. */
    private class DimSpan(color: Int, val stamp: Boolean) : ForegroundColorSpan(color)

    /* The stamps, then the foreign writing. That is looked for with the stamps
       already gone: a stamp beside it is not something left on the line to
       read. */
    fun find(text: String, foreign: Boolean): Pair<List<IntRange>, List<IntRange>> {
        val stamps = SiteStamps.ranges(text)
        return stamps to if (foreign) ForeignLetters.ranges(blank(text, stamps)) else emptyList()
    }

    fun dim(body: CharSequence, foreign: Boolean, color: Int): CharSequence {
        val (stamps, foreignWords) = find(body.toString(), foreign)
        if (stamps.isEmpty() && foreignWords.isEmpty()) return body
        val sb = body as? SpannableStringBuilder ?: SpannableStringBuilder(body)
        fun mark(ranges: List<IntRange>, stamp: Boolean) {
            for (r in ranges) {
                sb.setSpan(DimSpan(color, stamp), r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        mark(stamps, stamp = true)
        mark(foreignWords, stamp = false)
        return sb
    }

    /* The chapter as the voice reads it. Exactly as long as what is on the
       page, with spaces where something is left out, so that a place in one is
       the same place in the other. */
    fun spoken(body: Spanned): CharSequence = blankDimmed(body) { true }

    /* The chapter as its paragraphs are numbered. A stamp is not in the
       translation, so a line of its own must not count: the same number has
       to mean the same paragraph in both languages. */
    fun numbered(body: Spanned): CharSequence = blankDimmed(body) { it.stamp }

    private fun blankDimmed(body: Spanned, which: (DimSpan) -> Boolean): CharSequence {
        val dims = body.getSpans(0, body.length, DimSpan::class.java).filter(which)
        if (dims.isEmpty()) return body
        return blank(body.toString(), dims.map { body.getSpanStart(it) until body.getSpanEnd(it) })
    }

    fun blank(text: String, ranges: List<IntRange>): String {
        val out = StringBuilder(text)
        for (r in ranges) for (i in r) out.setCharAt(i, ' ')
        return out.toString()
    }

    private val SPACES_RE = Regex(" {2,}")
    private val SPACE_BEFORE_MARK_RE = Regex(" +(?=[,.!?;:)\\]])")

    /* Closes the holes blanking left in a sentence: the voice would hesitate
       at them, and a speech edit for two words would not match across one.
       A space before ’ stays, since ’ also opens a word: ’90s. */
    fun closeGaps(sentence: String): String =
        sentence.replace(SPACE_BEFORE_MARK_RE, "").replace(SPACES_RE, " ").trim()
}
