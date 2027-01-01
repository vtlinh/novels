package dev.vtlinh.noveldownloader

import kotlin.math.abs

/* A line as a page prints it. `start` and `end` are along the line, `end`
   null when its font does not say how wide it is; `across` is how far down
   or up the page it sits. */
internal class PdfLine(
    val text: String,
    val start: Double,
    val end: Double?,
    val across: Double,
    val height: Double,
)

/* Puts printed lines back together into paragraphs. Each line in a chapter
   is a paragraph to the reader, so a line that only ended because the page
   did has to go on. The whole book says how wide a full line is and how far
   apart lines are. */
internal class PdfLines(private val pages: List<List<PdfLine>>) {

    private val fullWidth = median(
        pages.mapNotNull { page -> page.mapNotNull { it.end }.maxOrNull()?.minus(page.minOf { it.start }) },
    )

    private val usualStep = median(pages.flatMap { it.zipWithNext() }.filter { (a, b) -> sameSize(a, b) }.map { (a, b) -> step(a, b) })

    private val words by lazy { pages.flatten().flatMap { WORD.findAll(it.text.lowercase()).map { w -> w.value } }.toSet() }

    fun text(page: List<PdfLine>): String {
        val left = page.minOfOrNull { it.start } ?: return ""
        val out = StringBuilder(page[0].text)
        for ((line, next) in page.zipWithNext()) {
            if (goesOn(line, next, left)) join(out, next.text) else out.append('\n').append(next.text)
        }
        return out.toString()
    }

    /* The next line carries the same paragraph on when the word it starts
       with had no room left on this one. */
    private fun goesOn(line: PdfLine, next: PdfLine, left: Double): Boolean {
        val end = line.end ?: return false
        if (line.text.isBlank() || next.text.isBlank() || !sameSize(line, next)) return false
        if (step(line, next) > usualStep * 1.2) return false
        if (next.start - line.start > line.height / 2) return false
        val letter = (end - line.start) / line.text.length
        val word = next.text.trimStart().substringBefore(' ').length + 1
        return end - left + word * letter > fullWidth
    }

    /* A word cut by the end of the line is whole again when the book has it
       whole elsewhere; otherwise the dash may be its own. */
    private fun join(out: StringBuilder, next: String) {
        while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
        val cut = CUT_WORD.find(out)
        if (cut == null) {
            /* a long dash between two words has no space after it */
            if (!LONG_DASH.containsMatchIn(out)) out.append(' ')
        } else if (next[0].isLowerCase()) {
            val whole = cut.groupValues[1] + next.takeWhile { it.isLetter() }
            if (cut.groupValues[2] == SOFT_HYPHEN || whole.lowercase() in words) out.setLength(out.length - 1)
        }
        out.append(next)
    }

    private fun sameSize(a: PdfLine, b: PdfLine) = abs(a.height - b.height) <= a.height / 10

    private fun step(a: PdfLine, b: PdfLine) = abs(a.across - b.across)

    private fun median(all: List<Double>) = all.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }

    private companion object {
        const val SOFT_HYPHEN = "\u00AD"
        val CUT_WORD = Regex("(\\p{L}+)([-\u2010$SOFT_HYPHEN])$")
        val LONG_DASH = Regex("\\S—$")
        val WORD = Regex("\\p{L}+")
    }
}
