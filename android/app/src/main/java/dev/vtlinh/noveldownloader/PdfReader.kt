package dev.vtlinh.noveldownloader

import java.io.ByteArrayOutputStream

/* What the bytes of a PDF spell out, one value at a time: a number is a
   Double, a text in () or <> its raw ByteArray, [] a List and << >> a Map
   by key. Anything else is an Op. A damaged file ends early rather than
   failing. */
internal class PdfReader(private val b: ByteArray, var at: Int = 0) {

    data class Name(val text: String)

    data class Op(val text: String)

    /* "12 0 R": the object numbered 12 */
    data class Ref(val id: Int)

    /* The next value, or null at the end. */
    fun next(): Any? {
        while (at < b.size) {
            val c = char(at)
            when {
                isSpace(c) || c in "){}" -> at++
                c == '%' -> while (at < b.size && char(at) != '\n' && char(at) != '\r') at++
                c == '(' -> return literal()
                c == '<' && charOrNul(at + 1) == '<' -> {
                    at += 2
                    return dictionary(collect(">>"))
                }
                c == '<' -> return hex()
                c == '>' && charOrNul(at + 1) == '>' -> {
                    at += 2
                    return Op(">>")
                }
                c == '>' -> at++
                c == '[' -> {
                    at++
                    return collect("]")
                }
                c == ']' -> {
                    at++
                    return Op("]")
                }
                c == '/' -> {
                    at++
                    return Name(word())
                }
                else -> return word().let { number(it) ?: Op(it) }
            }
        }
        return null
    }

    private fun char(i: Int) = (b[i].toInt() and 0xFF).toChar()

    private fun charOrNul(i: Int) = if (i < b.size) char(i) else '\u0000'

    private fun word(): String {
        val from = at
        while (at < b.size && !isSpace(char(at)) && char(at) !in DELIMITERS) at++
        return String(b, from, at - from, Charsets.ISO_8859_1)
    }

    private fun number(word: String): Double? =
        if (word[0].let { it in '0'..'9' || it in "+-." }) word.toDoubleOrNull() else null

    /* The values up to the closing mark. A closing mark of another kind
       means this one is missing, and ends it too. */
    private fun collect(end: String): List<Any> {
        val out = ArrayList<Any>()
        while (true) {
            val v = next() ?: return out
            if (v !is Op) {
                out.add(v)
                continue
            }
            if (v.text == end || v.text == "]" || v.text == ">>" || v.text == "endobj") return out
            val id = if (v.text == "R" && out.size >= 2) out[out.size - 2] as? Double else null
            if (id == null) {
                out.add(v)
            } else {
                out.removeAt(out.lastIndex)
                out[out.lastIndex] = Ref(id.toInt())
            }
        }
    }

    private fun dictionary(values: List<Any>): Map<String, Any> {
        val out = HashMap<String, Any>()
        for (i in 0 until values.size - 1 step 2) (values[i] as? Name)?.let { out[it.text] = values[i + 1] }
        return out
    }

    private fun hex(): ByteArray {
        val from = ++at
        while (at < b.size && char(at) != '>') at++
        return fromHex(String(b, from, at++ - from, Charsets.ISO_8859_1))
    }

    private fun literal(): ByteArray {
        val out = ByteArrayOutputStream()
        var depth = 1
        at++
        while (at < b.size) {
            val c = char(at++)
            if (c == '\\') {
                escaped(out)
                continue
            }
            if (c == '(') depth++
            if (c == ')' && --depth == 0) break
            out.write(c.code)
        }
        return out.toByteArray()
    }

    private fun escaped(out: ByteArrayOutputStream) {
        val c = charOrNul(at++)
        when (c) {
            'n' -> out.write('\n'.code)
            'r' -> out.write('\r'.code)
            't' -> out.write('\t'.code)
            'b' -> out.write('\b'.code)
            'f' -> out.write(12)
            '\n' -> {}
            '\r' -> if (charOrNul(at) == '\n') at++
            in '0'..'7' -> {
                var code = c - '0'
                repeat(2) { if (charOrNul(at) in '0'..'7') code = code * 8 + (char(at++) - '0') }
                out.write(code)
            }
            else -> out.write(c.code)
        }
    }

    companion object {
        private const val DELIMITERS = "()<>[]{}/%"

        fun isSpace(c: Char) = c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\u000C' || c == '\u0000'

        fun fromHex(text: String): ByteArray {
            val digits = text.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            return digits.chunked(2).map { it.padEnd(2, '0').toInt(16).toByte() }.toByteArray()
        }
    }
}
