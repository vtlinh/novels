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
    private class DimSpan(color: Int) : ForegroundColorSpan(color)

    fun ranges(text: String, foreign: Boolean): List<IntRange> =
        SiteStamps.ranges(text) + if (foreign) ForeignLetters.ranges(text) else emptyList()

    fun dim(body: CharSequence, foreign: Boolean, color: Int): CharSequence {
        val ranges = ranges(body.toString(), foreign)
        if (ranges.isEmpty()) return body
        val sb = body as? SpannableStringBuilder ?: SpannableStringBuilder(body)
        for (r in ranges) {
            sb.setSpan(DimSpan(color), r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    /* The chapter as the voice reads it. Exactly as long as what is on the
       page, with spaces where something is left out, so that a place in one is
       the same place in the other. */
    fun spoken(body: Spanned): CharSequence {
        val dims = body.getSpans(0, body.length, DimSpan::class.java)
        if (dims.isEmpty()) return body
        return blank(body.toString(), dims.map { body.getSpanStart(it) until body.getSpanEnd(it) })
    }

    fun blank(text: String, ranges: List<IntRange>): String {
        val out = StringBuilder(text)
        for (r in ranges) for (i in r) out.setCharAt(i, ' ')
        return out.toString()
    }

    private val SPACES_RE = Regex(" {2,}")
    private val SPACE_BEFORE_MARK_RE = Regex(" +(?=[,.!?;:)\\]”’])")

    /* Closes the holes blanking left in a sentence: the voice would hesitate
       at them, and a speech edit for two words would not match across one. */
    fun closeGaps(sentence: String): String =
        sentence.replace(SPACE_BEFORE_MARK_RE, "").replace(SPACES_RE, " ").trim()
}
