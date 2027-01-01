package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.BookBytes.hasAt
import dev.vtlinh.noveldownloader.BookBytes.u16
import dev.vtlinh.noveldownloader.BookBytes.u32
import java.io.ByteArrayOutputStream

/* A Kindle book (.mobi, .azw, .azw3): a Palm database of numbered records.
   Record 0 describes the book, the text follows it, and the pictures come
   after the text. A newer file holds a second, better copy of the book
   further in, with a describing record of its own (`Header.kf8`). */
internal class KindleFile private constructor(private val bytes: ByteArray, private val offsets: IntArray) {

    val size get() = offsets.size

    /* The Palm database's own name: short, with underscores for spaces. */
    val name: String
        get() {
            val end = (0 until 32).firstOrNull { bytes[it] == 0.toByte() } ?: 32
            return String(bytes, 0, end, Charsets.UTF_8).replace('_', ' ').trim()
        }

    fun record(index: Int): ByteArray? {
        if (index !in offsets.indices) return null
        return bytes.copyOfRange(offsets[index], offsets.getOrElse(index + 1) { bytes.size })
    }

    /* What a describing record says. Byte positions are from its start: the
       16-byte PalmDOC header, then "MOBI" and its header, then the optional
       "EXTH" list of details. */
    class Header(
        val compression: Int,
        val textLength: Int,
        val textRecords: Int,
        val encrypted: Boolean,
        val encoding: Int,
        /* which extra entries end every text record; see trailSize */
        val trailFlags: Int,
        /* the record the pictures start at, or -1 */
        val firstPicture: Int,
        val title: String,
        val author: String,
        val description: String,
        val isbn: String,
        /* the cover's place among the pictures, or -1 */
        val cover: Int,
        val thumbnail: Int,
        /* the record describing the newer copy of the book, or -1 */
        val kf8: Int,
        /* in a newer copy, its list of parts, counted in records from this
           one, or -1 */
        val parts: Int,
    )

    fun header(index: Int): Header? {
        val rec = record(index)?.takeIf { it.size >= 16 } ?: return null
        val mobi = rec.size >= 24 && hasAt(rec, 16, "MOBI")
        val length = if (mobi) u32(rec, 20) else 0
        val encoding = if (mobi && rec.size >= 32) u32(rec, 28) else 1252
        val details = if (mobi) details(rec, 16 + length) else emptyMap()
        fun text(type: Int) = details[type].orEmpty().map { decode(it, encoding) }.filter { it.isNotEmpty() }
        fun number(type: Int) = details[type]?.lastOrNull()?.takeIf { it.size >= 4 }?.let { u32(it, 0) } ?: -1
        return Header(
            compression = u16(rec, 0),
            textLength = u32(rec, 4),
            textRecords = u16(rec, 8),
            encrypted = u16(rec, 12) != 0,
            encoding = encoding,
            trailFlags = if (length >= 0xE4 && rec.size >= 0xF4) u16(rec, 0xF2) else 0,
            firstPicture = (if (mobi && rec.size >= 112) u32(rec, 108) else -1)
                .let { if (it in 1 until size) it else -1 },
            title = text(503).lastOrNull() ?: if (mobi) fullName(rec, encoding) else "",
            author = text(100).joinToString(", "),
            description = text(103).lastOrNull().orEmpty(),
            isbn = text(104).firstOrNull().orEmpty(),
            cover = number(201),
            thumbnail = number(202),
            kf8 = number(121),
            /* only version 8 keeps the list there; older ones, other things */
            parts = if (length >= 184 && rec.size >= 196 && u32(rec, 36) == 8) u32(rec, 192) else -1,
        )
    }

    private fun fullName(rec: ByteArray, encoding: Int): String {
        if (rec.size < 92) return ""
        val at = u32(rec, 84)
        val length = u32(rec, 88)
        if (length !in 1..400 || at < 0 || at > rec.size - length) return ""
        return decode(rec.copyOfRange(at, at + length), encoding)
    }

    /* The EXTH entries by type; a type can repeat (one entry per author). */
    private fun details(rec: ByteArray, at: Int): Map<Int, List<ByteArray>> {
        if (!hasAt(rec, at, "EXTH") || at + 12 > rec.size) return emptyMap()
        val out = HashMap<Int, MutableList<ByteArray>>()
        var p = at + 12
        repeat(u32(rec, at + 8)) {
            if (p + 8 > rec.size) return out
            val length = u32(rec, p + 4)
            if (length < 8 || length > rec.size - p) return out
            out.getOrPut(u32(rec, p)) { ArrayList() }.add(rec.copyOfRange(p + 8, p + length))
            p += length
        }
        return out
    }

    /* The book's text as HTML, or null when it is packed in a way this
       does not read. `index` is the record `header` came from. */
    fun html(index: Int, header: Header): String? {
        if (header.compression != PLAIN && header.compression != PALMDOC) return null
        if (header.textRecords <= 0 || index + header.textRecords >= size) return null
        val out = ByteArrayOutputStream()
        for (r in index + 1..index + header.textRecords) {
            val rec = record(r) ?: return null
            val chunk = rec.copyOf(rec.size - trailSize(rec, header.trailFlags))
            out.write(if (header.compression == PALMDOC) unpack(chunk) else chunk)
        }
        val all = out.toByteArray()
        val length = listOf(header.textLength, bookEnd(index, header)).filter { it > 0 }.minOrNull() ?: all.size
        return decode(all.copyOf(minOf(length, all.size)), header.encoding)
    }

    /* A newer copy's text is several parts run together: the book, and then
       its styles and drawings, which are not for reading. Where the first
       one ends, or 0 when there is no list of them. */
    private fun bookEnd(index: Int, header: Header): Int {
        val list = if (header.parts > 0) record(index + header.parts) else null
        return if (list != null && list.size >= 20 && hasAt(list, 0, "FDST")) u32(list, 16) else 0
    }

    /* The records from the first picture on, one entry each and null for one
       that is not a picture: a book counts every record when it names a
       picture by number, its fonts included. */
    fun pictures(header: Header): List<ByteArray?> {
        if (header.firstPicture < 0) return emptyList()
        return (0 until size - header.firstPicture).map { picture(header, it) }
    }

    /* The picture `index` places after the first, or null. */
    fun picture(header: Header, index: Int): ByteArray? {
        if (header.firstPicture < 0 || index < 0) return null
        return record(header.firstPicture + index)?.let { BookBytes.pictureIn(it) }
            ?.takeIf { it.size <= BookBytes.MAX_PICTURE }
    }

    companion object {
        private const val PLAIN = 1
        private const val PALMDOC = 2

        fun isKindle(bytes: ByteArray) = hasAt(bytes, 60, "BOOKMOBI")

        fun open(bytes: ByteArray): KindleFile? {
            if (!isKindle(bytes) || bytes.size < 78) return null
            val n = u16(bytes, 76)
            if (n == 0 || bytes.size < 78 + n * 8) return null
            val offsets = IntArray(n) { u32(bytes, 78 + it * 8) }
            var last = 0
            for (at in offsets) {
                if (at < last || at > bytes.size) return null
                last = at
            }
            return KindleFile(bytes, offsets)
        }

        /* How many bytes at the end of a text record are not text. Each set
           bit above the lowest is one entry, which ends with its own size;
           the lowest bit is the rest of a letter cut by the record's end,
           repeated at the start of the next one, and is counted last. */
        internal fun trailSize(data: ByteArray, flags: Int): Int {
            var end = data.size
            repeat(Integer.bitCount(flags and 0xFFFE)) {
                val entry = sizeBefore(data, end)
                if (entry !in 1..end) return 0
                end -= entry
            }
            if (flags and 1 != 0 && end > 0) {
                end -= minOf(end, (data[end - 1].toInt() and 3) + 1)
            }
            return data.size - end
        }

        /* A number written so it can be read backwards from `end`: seven
           bits a byte, the high bit marking its first byte. */
        private fun sizeBefore(data: ByteArray, end: Int): Int {
            var result = 0
            for (k in 0 until minOf(4, end)) {
                val b = data[end - 1 - k].toInt() and 0xFF
                result = result or ((b and 0x7F) shl (7 * k))
                if (b and 0x80 != 0) break
            }
            return result
        }

        private fun unpack(data: ByteArray): ByteArray {
            var out = ByteArray(8192)
            var n = 0
            fun add(b: Int) {
                if (n == out.size) out = out.copyOf(n * 2)
                out[n++] = b.toByte()
            }
            var i = 0
            while (i < data.size) {
                val c = data[i++].toInt() and 0xFF
                when {
                    c == 0 || c in 9..0x7F -> add(c)
                    c in 1..8 -> repeat(minOf(c, data.size - i)) { add(data[i++].toInt()) }
                    c >= 0xC0 -> {
                        add(' '.code)
                        add(c xor 0x80)
                    }
                    i < data.size -> {
                        val pair = (c shl 8) or (data[i++].toInt() and 0xFF)
                        val distance = (pair shr 3) and 0x7FF
                        if (distance in 1..n) repeat((pair and 7) + 3) { add(out[n - distance].toInt()) }
                    }
                }
            }
            return out.copyOf(n)
        }

        private fun decode(data: ByteArray, encoding: Int): String {
            val cs = if (encoding == 1252) BookBytes.WINDOWS_1252 else Charsets.UTF_8
            return String(data, cs).replace("\u0000", "").trim()
        }
    }
}
