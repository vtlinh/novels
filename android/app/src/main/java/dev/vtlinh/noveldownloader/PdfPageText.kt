package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.PdfReader.Name
import dev.vtlinh.noveldownloader.PdfReader.Op
import kotlin.math.abs
import kotlin.math.hypot

/* Follows the drawing of one page and writes down the lines as they are
   printed. The file says where each piece goes, not which words belong
   together: a piece lower or higher than the last starts a new line, and
   a gap on the same line is a space. */
internal class PdfPageText(private val file: PdfFile) {

    private val sb = StringBuilder()
    private val overprint = Overprint(sb)
    private val drawn = LinkedHashSet<PdfFile.Obj>()

    /* The printed lines, top to bottom as the page draws them. */
    val lines = ArrayList<PdfLine>()

    /* The pictures the page draws, in order, each once. */
    val pictures: Collection<PdfFile.Obj> get() = drawn

    /* where the page is moved, turned and scaled to, and the same for the
       start of the line being printed */
    private var page = UNMOVED
    private var line = UNMOVED
    private val saved = ArrayList<Matrix>()

    private var font = PdfFont.PLAIN
    private var size = 1.0
    private var letterGap = 0.0
    private var wordGap = 0.0
    private var leading = 0.0
    /* how much narrower or wider than usual letters are printed */
    private var stretch = 1.0

    /* The piece being printed: where it starts, how tall its letters are,
       and how far it has run; null when its font does not say how wide. */
    private var placed = true
    private var pieceX = 0.0
    private var pieceY = 0.0
    private var pieceHeight = 0.0
    private var scale = 1.0
    private var run: Double? = null

    /* The line it is on: where that starts, both ways, and how far it
       reaches. */
    private var started = false
    private var lineStart = 0.0
    private var lineAcross = 0.0
    private var pieceStart = 0.0
    private var reach = 0.0

    fun read(contents: ByteArray, resources: Map<String, Any>) {
        draw(contents, resources, 0)
        overprint.moved(newLine = true)
        endLine()
    }

    /* Hands over the line in the buffer, which then holds only the next. */
    private fun endLine() {
        measure()
        val text = ImportedBook.cleanText(sb.toString())
        if (text.isNotEmpty()) lines.add(PdfLine(text, lineStart, reach.takeIf { !it.isNaN() }, lineAcross, pieceHeight))
        sb.clear()
    }

    /* How far the line reaches with the piece just printed; not a number
       once any piece of it has no known width. */
    private fun measure() {
        reach = maxOf(reach, pieceStart + (run ?: Double.NaN) * scale)
    }

    private fun draw(contents: ByteArray, resources: Map<String, Any>, depth: Int) {
        val fonts = file.dict(resources["Font"])
        val objects = file.dict(resources["XObject"])
        val reader = PdfReader(contents)
        val given = ArrayList<Any>()
        fun n(back: Int) = given.getOrNull(given.size - back) as? Double ?: 0.0
        fun matrix() = Matrix(n(6), n(5), n(4), n(3), n(2), n(1))
        while (true) {
            val v = reader.next() ?: return
            if (v !is Op) {
                given.add(v)
                continue
            }
            when (v.text) {
                "q" -> saved.add(page)
                "Q" -> saved.removeLastOrNull()?.let { page = it }
                "cm" -> page = matrix() * page
                "BT" -> place(UNMOVED)
                "Tm" -> place(matrix())
                "Td" -> move(n(2), n(1))
                "TD" -> {
                    leading = -n(1)
                    move(n(2), n(1))
                }
                "TL" -> leading = n(1)
                "T*" -> nextLine()
                "Tf" -> {
                    size = abs(n(1))
                    font = (given.getOrNull(given.size - 2) as? Name)?.let { fonts[it.text] }
                        ?.let { file.font(it) } ?: PdfFont.PLAIN
                }
                "Tc" -> letterGap = n(1)
                "Tw" -> wordGap = n(1)
                "Tz" -> stretch = n(1) / 100
                "Tj" -> (given.lastOrNull() as? ByteArray)?.let { print(it) }
                "'", "\"" -> {
                    if (v.text == "\"") {
                        wordGap = n(3)
                        letterGap = n(2)
                    }
                    nextLine()
                    (given.lastOrNull() as? ByteArray)?.let { print(it) }
                }
                "TJ" -> for (item in given.lastOrNull() as? List<*> ?: emptyList<Any>()) {
                    if (item is ByteArray) print(item)
                    if (item is Double) {
                        if (-item / 1000 > SPACE_SHARE) space()
                        run = run?.minus(item * size / 1000 * stretch)
                    }
                }
                "Do" -> (given.lastOrNull() as? Name)?.let { file.obj(objects[it.text]) }?.let { drawObject(it, resources, depth) }
                "ID" -> skipPicture(contents, reader)
            }
            given.clear()
        }
    }

    /* A picture, or a drawing of its own printed on the page. */
    private fun drawObject(obj: PdfFile.Obj, resources: Map<String, Any>, depth: Int) {
        when (obj.dict["Subtype"]) {
            Name("Image") -> drawn.add(obj)
            Name("Form") -> {
                val contents = file.stream(obj) ?: return
                if (depth >= MAX_DEPTH) return
                val before = page
                val m = file.list(obj.dict["Matrix"]).filterIsInstance<Double>()
                if (m.size == 6) page = Matrix(m[0], m[1], m[2], m[3], m[4], m[5]) * page
                draw(contents, file.dict(obj.dict["Resources"]).ifEmpty { resources }, depth + 1)
                page = before
                placed = true
            }
        }
    }

    /* A small picture can be written straight into the drawing. */
    private fun skipPicture(contents: ByteArray, reader: PdfReader) {
        fun space(i: Int) = i !in contents.indices || PdfReader.isSpace(contents[i].toInt().toChar())
        var i = reader.at
        while (i < contents.size && !(space(i) && BookBytes.hasAt(contents, i + 1, "EI") && space(i + 3))) i++
        reader.at = minOf(contents.size, i + 3)
    }

    private fun place(at: Matrix) {
        line = at
        placed = true
    }

    private fun move(x: Double, y: Double) = place(Matrix(1.0, 0.0, 0.0, 1.0, x, y) * line)

    private fun nextLine() = move(0.0, -(if (leading == 0.0) size else leading))

    private fun print(raw: ByteArray) {
        if (placed) startPiece()
        val codes = font.codes(raw)
        sb.append(font.text(codes))
        for (code in codes) {
            val width = font.width(code)
            run = if (width == null) null
            else run?.plus((width * size / 1000 + letterGap + if (font.isSpace(code)) wordGap else 0.0) * stretch)
        }
    }

    private fun startPiece() {
        val at = line * page
        val scale = hypot(at.a, at.b).takeIf { it > 0 } ?: 1.0
        val height = size * scale
        /* from the start of the last piece, along this line and across it */
        val dx = at.x - pieceX
        val dy = at.y - pieceY
        val along = (dx * at.a + dy * at.b) / scale
        val across = (dy * at.a - dx * at.b) / scale
        val start = (at.x * at.a + at.y * at.b) / scale
        val newLine = !started || abs(across) > LINE_SHIFT * maxOf(height, pieceHeight)
        measure()
        if (started && hypot(along, across) <= OVERPRINT_SHIFT * height) {
            overprint.again()
        } else {
            overprint.moved(newLine)
            val before = sb.length
            if (newLine) {
                if (started) endLine()
                lineStart = start
                lineAcross = (at.y * at.a - at.x * at.b) / scale
                reach = start
            } else if (isGap(along / scale)) {
                space()
            }
            overprint.start(afterGap = sb.length > before)
        }
        pieceX = at.x
        pieceY = at.y
        pieceStart = start
        pieceHeight = height
        this.scale = scale
        run = 0.0
        started = true
        placed = false
    }

    private fun isGap(along: Double): Boolean {
        val end = run ?: return abs(along) >= GUESSED_GAP
        return along - end > SPACE_SHARE * size || along - end < -size
    }

    private fun space() {
        if (sb.isNotEmpty() && !sb.endsWith(" ")) sb.append(' ')
    }

    /* Where a point goes: x' = a x + c y + this.x, y' = b x + d y + this.y. */
    private class Matrix(val a: Double, val b: Double, val c: Double, val d: Double, val x: Double, val y: Double) {
        /* this first, then `next` */
        operator fun times(next: Matrix) = Matrix(
            a * next.a + b * next.c, a * next.b + b * next.d,
            c * next.a + d * next.c, c * next.b + d * next.d,
            x * next.a + y * next.c + next.x, x * next.b + y * next.d + next.y,
        )
    }

    private companion object {
        val UNMOVED = Matrix(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

        /* Shares of the letter size. Two prints of one word are closer than
           the narrowest letter is wide, a raised note is still on its line,
           and a tight space is a little over a tenth. */
        const val OVERPRINT_SHIFT = 0.05
        const val LINE_SHIFT = 0.5
        const val SPACE_SHARE = 0.1

        /* how far the next piece starts when the letters' width is unknown */
        const val GUESSED_GAP = 12.0

        /* a drawing that holds itself would never end */
        const val MAX_DEPTH = 8
    }
}

/* Shadowed and outlined lettering is the same words printed several
   times, each a hair's breadth from the last, and read as they come they
   repeat: "Converted to Converted to Converted to". Only the fullest
   print is kept. The prints do not all stop at the same letter, so what
   the kept one has past the shortest is what the next piece of the line
   starts with, and is taken off there. */
internal class Overprint(private val sb: StringBuilder) {
    private var pieceAt = 0
    /* where the newest print starts; the kept one is before it */
    private var printAt = 0
    private var shortest: String? = null
    private var overhang = ""
    private var carried = ""

    /* A piece of text starts where the buffer now ends. After a word gap
       it is a word of its own, whatever it starts with. */
    fun start(afterGap: Boolean = false) {
        pieceAt = sb.length
        if (afterGap) carried = ""
    }

    /* the same spot is about to be printed over */
    fun again() {
        settle()
        val text = sb.substring(minOf(pieceAt, sb.length))
        if (text.isBlank()) return
        if (shortest == null) shortest = text
        printAt = sb.length
    }

    /* the next text goes somewhere else */
    fun moved(newLine: Boolean) {
        settle()
        if (carried.isNotEmpty() && sb.startsWith(carried, pieceAt)) {
            sb.delete(pieceAt, pieceAt + carried.length)
        }
        carried = if (newLine) "" else overhang
        overhang = ""
        shortest = null
    }

    private fun settle() {
        val short = shortest ?: return
        val kept = sb.substring(pieceAt, printAt)
        val now = sb.substring(printAt)
        if (now.isEmpty()) return
        if (!samePrint(kept, now)) {
            /* other words: both stay, and nothing later reaches back past them */
            pieceAt = printAt
            shortest = null
            overhang = ""
            return
        }
        val laterStays = markOf(now).length >= markOf(kept).length
        if (laterStays) sb.delete(pieceAt, printAt) else sb.setLength(printAt)
        printAt = sb.length
        val least = if (markOf(now).length < markOf(short).length) now else short
        shortest = least
        val fullest = if (laterStays) now else kept
        overhang = fullest.substring(fullest.commonPrefixWith(least).length)
    }

    /* One print can run on past the other, but only past its end. A
       single mark can also be doubled within a print ("--" for a "-"). */
    private fun samePrint(a: String, b: String): Boolean {
        val x = markOf(a)
        val y = markOf(b)
        return x.isNotEmpty() && y.isNotEmpty() && (x.startsWith(y) || y.startsWith(x))
    }

    private fun markOf(s: String) = s.trim().let { t -> if (t.all { it == t[0] }) t.take(1) else t }
}
