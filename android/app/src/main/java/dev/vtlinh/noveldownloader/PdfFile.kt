package dev.vtlinh.noveldownloader

import dev.vtlinh.noveldownloader.PdfReader.Name
import dev.vtlinh.noveldownloader.PdfReader.Op
import dev.vtlinh.noveldownloader.PdfReader.Ref
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater

/* A PDF: numbered objects that point at each other. Its pages are read from
   them in order, with the words and pictures each one draws. */
internal class PdfFile(private val bytes: ByteArray) {

    class Obj(val id: Int, val value: Any?, val stream: ByteArray?) {
        @Suppress("UNCHECKED_CAST")
        val dict get() = value as? Map<String, Any> ?: emptyMap()
    }

    class Page(val text: String, val pictures: List<ByteArray>)

    private val objects = LinkedHashMap<Int, Obj>().also { readObjects(it) }

    private val fonts = HashMap<Any, PdfFont>()

    /* ---- what a value stands for ---- */

    fun get(value: Any?): Any? = if (value is Ref) objects[value.id]?.value else value

    fun obj(value: Any?): Obj? = (value as? Ref)?.let { objects[it.id] }

    @Suppress("UNCHECKED_CAST")
    fun dict(value: Any?): Map<String, Any> = get(value) as? Map<String, Any> ?: emptyMap()

    fun list(value: Any?): List<Any> = (get(value) as? List<*>)?.filterNotNull().orEmpty()

    fun stream(value: Any?): ByteArray? = obj(value)?.let { stream(it) }

    fun font(value: Any): PdfFont = fonts.getOrPut(value) { PdfFont.of(this, dict(value)) }

    /* ---- objects ---- */

    /* A PDF saved again after an edit keeps the old object and adds the new
       one at the end, so the last of a number is the one that counts. */
    private fun readObjects(out: MutableMap<Int, Obj>) {
        var from = 0
        while (true) {
            val at = indexOf("obj", from)
            if (at < 0) return
            from = at + 3
            val before = String(bytes, maxOf(0, at - 24), minOf(at, 24), Charsets.ISO_8859_1)
            val id = OBJECT_NUMBER.find(before)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val reader = PdfReader(bytes, from)
            val value = reader.next()
            from = reader.at
            val data = if (value is Map<*, *> && reader.next() == Op("stream")) streamAt(reader.at, value["Length"]) else null
            if (data != null) from = data.last + 1
            val obj = Obj(id, value, data?.let { bytes.copyOfRange(it.first, it.last + 1) })
            out[id] = obj
            if (obj.dict["Type"] == Name("ObjStm")) unpackObjects(obj, out)
        }
    }

    /* Newer files pack their small objects together: pairs of a number and
       a place, then the objects. */
    private fun unpackObjects(pack: Obj, out: MutableMap<Int, Obj>) {
        val data = stream(pack) ?: return
        val first = (pack.dict["First"] as? Double)?.toInt() ?: return
        val head = PdfReader(data)
        repeat((pack.dict["N"] as? Double)?.toInt() ?: return) {
            val id = (head.next() as? Double)?.toInt() ?: return
            val at = (head.next() as? Double)?.toInt() ?: return
            if (first + at in data.indices) out[id] = Obj(id, PdfReader(data, first + at).next(), null)
        }
    }

    /* The bytes of a stream whose word "stream" ends at `after`. The length
       can be missing, or kept in another object. */
    private fun streamAt(after: Int, length: Any?): IntRange {
        var start = after
        if (BookBytes.hasAt(bytes, start, "\r")) start++
        if (BookBytes.hasAt(bytes, start, "\n")) start++
        val end = (length as? Double)?.let { start + it.toLong() }
        if (end != null && end in start..bytes.size) return start until end.toInt()
        return start until indexOf("endstream", start).let { if (it < 0) bytes.size else it }
    }

    private fun indexOf(text: String, from: Int): Int {
        val first = text[0].code.toByte()
        for (i in from..bytes.size - text.length) {
            if (bytes[i] == first && BookBytes.hasAt(bytes, i, text)) return i
        }
        return -1
    }

    /* A locked file says so in its trailer, or in newer files in the
       dictionary of the stream that took the trailer's place. */
    val isLocked: Boolean
        get() {
            if (objects.values.any { it.dict["Type"] == Name("XRef") && "Encrypt" in it.dict }) return true
            val trailers = generateSequence(indexOf("trailer", 0)) { indexOf("trailer", it + 7) }.takeWhile { it >= 0 }
            return trailers.any { (PdfReader(bytes, it + 7).next() as? Map<*, *>)?.containsKey("Encrypt") == true }
        }

    /* ---- pages ---- */

    fun pages(): List<Page> {
        val drawn = orderedPages().map { (page, resources) -> PdfPageText(this).apply { read(contents(page), resources) } }
        val lines = PdfLines(drawn.map { it.lines })
        return drawn.map { page -> Page(lines.text(page.lines), page.pictures.mapNotNull { picture(it) }) }
    }

    /* Each page with what it draws from, which it can share with the pages
       beside it. A file whose list of pages is damaged gives them as they
       come. */
    private fun orderedPages(): List<Pair<Obj, Map<String, Any>>> {
        val out = LinkedHashMap<Obj, Map<String, Any>>()
        val seen = HashSet<Int>()
        fun walk(obj: Obj, shared: Map<String, Any>) {
            if (!seen.add(obj.id)) return
            val resources = dict(obj.dict["Resources"]).ifEmpty { shared }
            if (obj.dict["Type"] == Name("Page")) out[obj] = resources
            for (kid in list(obj.dict["Kids"])) obj(kid)?.let { walk(it, resources) }
        }
        val lists = objects.values.filter { it.dict["Type"] == Name("Pages") }
        for (top in lists.sortedBy { "Parent" in it.dict }) walk(top, emptyMap())
        if (out.isEmpty()) for (obj in objects.values) if (obj.dict["Type"] == Name("Page")) walk(obj, emptyMap())
        return out.toList()
    }

    /* A page's drawing can be cut into several streams at any point, even in
       the middle of a line, so they are read as the one they stand for. */
    private fun contents(page: Obj): ByteArray {
        val whole = ByteArrayOutputStream()
        val value = page.dict["Contents"]
        for (part in list(value).ifEmpty { listOfNotNull(value) }) {
            whole.write(stream(part) ?: continue)
            whole.write('\n'.code)
        }
        return whole.toByteArray()
    }

    /* ---- pictures ---- */

    /* Every picture in the file, whichever page draws it. */
    fun pictures(): Sequence<ByteArray> {
        /* what makes another picture see-through, not a picture itself */
        val masks = objects.values.flatMap { listOf(it.dict["SMask"], it.dict["Mask"]) }.filterIsInstance<Ref>()
            .map { it.id }.toSet()
        return objects.values.asSequence()
            .filter { it.dict["Subtype"] == Name("Image") && it.id !in masks }
            .mapNotNull { picture(it) }
            .distinctBy { it.contentHashCode() }
    }

    /* As a phone can show it: a JPEG as it is, plain dots as a PNG. */
    private fun picture(obj: Obj): ByteArray? {
        val raw = obj.stream ?: return null
        if (raw.size > BookBytes.MAX_PICTURE) return null
        return stream(obj)?.takeIf { BookBytes.isPictureAt(it, 0) } ?: png(obj)
    }

    /* Gray, colour or palette dots, wrapped as a PNG. Anything else (a mask,
       a CMYK plate) is left out. */
    private fun png(obj: Obj): ByteArray? {
        fun number(key: String) = (get(obj.dict[key]) as? Double)?.toInt()
        val w = number("Width") ?: return null
        val h = number("Height") ?: return null
        if (w !in 1..4000 || h !in 1..4000) return null
        val bits = number("BitsPerComponent") ?: 8
        val space = get(obj.dict["ColorSpace"])
        val palette = palette(space)
        val perDot = if (palette != null) 1 else components(space)
        if (!(bits == 8 && perDot in setOf(1, 3)) && !(bits in setOf(1, 2, 4) && perDot == 1)) return null
        val stride = (w * perDot * bits + 7) / 8
        val parms = parms(obj)
        val packed = if (predictor(obj) >= 10) {
            /* rows already packed the way a PNG packs them */
            val same = filters(obj).singleOrNull() in FLATE && parms["Columns"] == w.toDouble() &&
                (parms["Colors"] ?: 1.0) == perDot.toDouble()
            obj.stream.takeIf { same }
        } else {
            stream(obj)?.takeIf { it.size >= h * stride }?.let { packRows(it, h, stride) }
        } ?: return null
        val head = ByteArrayOutputStream()
        head.writeInt(w)
        head.writeInt(h)
        head.write(byteArrayOf(bits.toByte(), if (palette != null) 3 else if (perDot == 1) 0 else 2, 0, 0, 0))
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.writeChunk("IHDR", head.toByteArray())
        if (palette != null) out.writeChunk("PLTE", palette)
        out.writeChunk("IDAT", packed)
        out.writeChunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    /* Every row of a PNG starts with how it was packed; 0 is as it is. */
    private fun packRows(dots: ByteArray, rows: Int, stride: Int): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { z ->
            for (y in 0 until rows) {
                z.write(0)
                z.write(dots, y * stride, stride)
            }
        }
        return out.toByteArray()
    }

    /* How many numbers make one dot, or 0 for a kind not read here. */
    private fun components(space: Any?): Int {
        val parts = space as? List<*>
        return when (((parts?.firstOrNull() ?: space) as? Name)?.text) {
            "DeviceGray", "CalGray" -> 1
            "DeviceRGB", "CalRGB" -> 3
            "ICCBased" -> (dict(parts?.getOrNull(1))["N"] as? Double)?.toInt() ?: 0
            else -> 0
        }
    }

    /* [/Indexed base last-index colours]: the colours a picture's dots are
       numbers into, when there are three bytes for each: red, green, blue. */
    private fun palette(space: Any?): ByteArray? {
        val parts = space as? List<*> ?: return null
        if (parts.size < 4 || parts[0] != Name("Indexed")) return null
        val size = (((parts[2] as? Double) ?: return null).toInt() + 1) * 3
        val colours = get(parts[3]) as? ByteArray ?: stream(parts[3]) ?: return null
        return colours.takeIf { size in 3..768 && it.size == size }
    }

    private fun ByteArrayOutputStream.writeInt(v: Int) {
        for (shift in listOf(24, 16, 8, 0)) write(v ushr shift)
    }

    private fun ByteArrayOutputStream.writeChunk(type: String, data: ByteArray) {
        val body = type.toByteArray(Charsets.US_ASCII) + data
        writeInt(data.size)
        write(body)
        writeInt(CRC32().apply { update(body) }.value.toInt())
    }

    /* ---- packed streams ---- */

    private fun filters(obj: Obj): List<String> {
        val value = obj.dict["Filter"]
        return list(value).ifEmpty { listOfNotNull(get(value)) }.mapNotNull { (it as? Name)?.text }
    }

    private fun parms(obj: Obj): Map<String, Any> {
        val value = obj.dict["DecodeParms"]
        return dict(list(value).lastOrNull() ?: value)
    }

    private fun predictor(obj: Obj) = (parms(obj)["Predictor"] as? Double)?.toInt() ?: 1

    /* An object's stream unpacked, or null when it is packed in a way this
       does not read. A JPEG stays one. */
    fun stream(obj: Obj): ByteArray? {
        var data = obj.stream ?: return null
        if (predictor(obj) > 1) return null
        for (f in filters(obj)) {
            data = when (f) {
                in FLATE -> inflate(data) ?: return null
                "ASCIIHexDecode", "AHx" -> PdfReader.fromHex(String(data, Charsets.ISO_8859_1))
                "ASCII85Decode", "A85" -> ascii85(data)
                "DCTDecode", "DCT" -> data
                else -> return null
            }
        }
        return data
    }

    /* As much as can be unpacked: a file cut short still has its start. */
    private fun inflate(data: ByteArray): ByteArray? {
        fun run(nowrap: Boolean): ByteArray? {
            val inf = Inflater(nowrap)
            inf.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            try {
                while (!inf.finished()) {
                    val n = inf.inflate(buf)
                    if (n == 0) break
                    if (out.size() + n > MAX_UNPACKED) return null
                    out.write(buf, 0, n)
                }
            } catch (e: java.util.zip.DataFormatException) {
                /* what came out before the damage is kept */
            } finally {
                inf.end()
            }
            return out.toByteArray().takeIf { it.isNotEmpty() }
        }
        return run(false) ?: run(true)
    }

    /* Five printable characters for every four bytes, "z" for four zeros,
       and "~>" at the end. A short last group is padded with the highest
       digit and gives one byte fewer than it has characters. */
    private fun ascii85(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val group = IntArray(5)
        var n = 0
        fun flush() {
            if (n < 2) return
            for (k in n until 5) group[k] = 84
            val value = group.fold(0L) { sum, digit -> sum * 85 + digit }
            for (k in 0 until n - 1) out.write((value shr (24 - 8 * k)).toInt() and 0xFF)
            n = 0
        }
        for (b in data) {
            val c = b.toInt() and 0xFF
            if (c == '~'.code) break
            if (c == 'z'.code && n == 0) out.write(ByteArray(4))
            if (c !in '!'.code..'u'.code) continue
            group[n++] = c - '!'.code
            if (n == 5) flush()
        }
        flush()
        return out.toByteArray()
    }

    private companion object {
        val OBJECT_NUMBER = Regex("(?<!\\d)(\\d+)\\s+\\d+\\s+$")
        val FLATE = setOf("FlateDecode", "Fl")

        /* a full-page picture in plain dots, printed finely */
        const val MAX_UNPACKED = 24 * 1024 * 1024
    }
}
