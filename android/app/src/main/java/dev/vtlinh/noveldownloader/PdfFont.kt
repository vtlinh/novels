package dev.vtlinh.noveldownloader

import java.text.Normalizer

/* How one font's codes read and how wide they print. Most PDFs made today
   number the letters of each font as they please and say in a table
   ("ToUnicode") which letter each number is. */
internal class PdfFont private constructor(
    /* two bytes a letter instead of one */
    private val wide: Boolean,
    private val letters: Map<Int, String>,
    private val widths: Map<Int, Double>,
    private val otherWidth: Double?,
) {

    fun codes(raw: ByteArray): List<Int> =
        if (wide) (0 until raw.size - 1 step 2).map { BookBytes.u16(raw, it) } else raw.map { it.toInt() and 0xFF }

    fun isSpace(code: Int) = !wide && code == ' '.code

    /* A letter of a two-byte font that no table explains cannot be told. */
    fun text(codes: List<Int>): String = codes.joinToString("") { code ->
        letters[code]
            ?: if (wide) (if (letters.isEmpty()) "\uFFFD" else "")
            else String(byteArrayOf(code.toByte()), BookBytes.WINDOWS_1252)
    }

    /* In thousandths of the letter size; null when the font does not say. */
    fun width(code: Int): Double? = widths[code] ?: otherWidth

    companion object {
        /* a font the page does not describe */
        val PLAIN = PdfFont(false, emptyMap(), emptyMap(), null)

        fun of(file: PdfFile, font: Map<String, Any>): PdfFont {
            val table = HashMap<Int, String>()
            val codeBytes = file.stream(font["ToUnicode"])?.let { readTable(it, table) }
            val inner = file.list(font["DescendantFonts"]).firstOrNull()?.let { file.dict(it) }
            if (inner == null) {
                val first = (font["FirstChar"] as? Double)?.toInt() ?: 0
                val widths = file.list(font["Widths"]).withIndex()
                    .mapNotNull { (i, w) -> (file.get(w) as? Double)?.let { first + i to it } }.toMap()
                return PdfFont(false, named(file, font["Encoding"]) + table, widths, null)
            }
            /* widths go by the font's own numbers, which are the codes only
               in the usual encoding */
            val usual = (font["Encoding"] as? PdfReader.Name)?.text.orEmpty().startsWith("Identity")
            return if (usual) PdfFont(codeBytes != 1, table, wideWidths(file, inner["W"]), inner["DW"] as? Double ?: 1000.0)
            else PdfFont(codeBytes != 1, table, emptyMap(), null)
        }

        /* "first [w w w]" for letters in a row, or "first last w" for a run
           of one width. */
        private fun wideWidths(file: PdfFile, value: Any?): Map<Int, Double> {
            val out = HashMap<Int, Double>()
            val all = file.list(value).map { file.get(it) }
            var i = 0
            while (i + 1 < all.size) {
                val first = (all[i] as? Double)?.toInt() ?: return out
                val next = all[i + 1]
                if (next is List<*>) {
                    next.forEachIndexed { k, w -> (w as? Double)?.let { out[first + k] = it } }
                    i += 2
                } else {
                    val last = (next as? Double)?.toInt() ?: return out
                    val w = all.getOrNull(i + 2) as? Double ?: return out
                    for (code in first..minOf(last, 0xFFFF)) out[code] = w
                    i += 3
                }
            }
            return out
        }

        /* A one-byte font can say which letter some codes are by name
           instead; only names that differ from the plain table matter. */
        private fun named(file: PdfFile, encoding: Any?): Map<Int, String> {
            val out = HashMap<Int, String>()
            var code = 0
            for (v in file.list(file.dict(encoding)["Differences"])) {
                if (v is Double) code = v.toInt()
                if (v is PdfReader.Name) letterNamed(v.text).let { if (it != null) out[code] = it; code++ }
            }
            return out
        }

        private fun letterNamed(name: String): String? = GLYPHS[name]
            ?: UNICODE_NAME.matchEntire(name)?.let { it.groupValues[1].toInt(16).toChar().toString() }
            ?: ACCENTS[name.drop(1)]?.let { Normalizer.normalize(name.take(1) + it, Normalizer.Form.NFC) }

        /* Fills `out` with the letter of each code. Returns how many bytes a
           code takes, or null for an empty table. */
        private fun readTable(table: ByteArray, out: MutableMap<Int, String>): Int? {
            var codeBytes: Int? = null
            val reader = PdfReader(table)
            val row = ArrayList<Any>()
            while (true) {
                val v = reader.next() ?: return codeBytes
                if (v !is PdfReader.Op) {
                    row.add(v)
                    continue
                }
                if (v.text == "endbfchar") {
                    for ((code, letter) in row.filterIsInstance<ByteArray>().chunked(2).filter { it.size == 2 }) {
                        codeBytes = code.size
                        out[number(code)] = String(letter, Charsets.UTF_16BE)
                    }
                }
                if (v.text == "endbfrange") {
                    for ((from, to, letter) in row.chunked(3).filter { it.size == 3 }) {
                        val first = number(from as? ByteArray ?: continue)
                        val last = number(to as? ByteArray ?: continue)
                        codeBytes = from.size
                        for (code in first..minOf(last, 0xFFFF)) {
                            val k = code - first
                            out[code] = when (letter) {
                                is ByteArray -> String(letter, Charsets.UTF_16BE).let { it.dropLast(1) + it.takeLast(1).map { last -> last + k }.joinToString("") }
                                is List<*> -> String(letter.getOrNull(k) as? ByteArray ?: break, Charsets.UTF_16BE)
                                else -> break
                            }
                        }
                    }
                }
                row.clear()
            }
        }

        private fun number(code: ByteArray) = code.fold(0) { n, b -> (n shl 8) or (b.toInt() and 0xFF) }

        private val GLYPHS = mapOf(
            "ff" to "ff", "fi" to "fi", "fl" to "fl", "ffi" to "ffi", "ffl" to "ffl",
            "quoteleft" to "‘", "quoteright" to "’", "quotedblleft" to "“", "quotedblright" to "”",
            "endash" to "–", "emdash" to "—", "ellipsis" to "…", "hyphen" to "-", "space" to " ",
        )
        private val UNICODE_NAME = Regex("uni([0-9A-F]{4})")
        private val ACCENTS = mapOf(
            "grave" to "\u0300", "acute" to "\u0301", "circumflex" to "\u0302", "tilde" to "\u0303",
            "dieresis" to "\u0308", "ring" to "\u030A", "caron" to "\u030C", "cedilla" to "\u0327",
        )
    }
}
