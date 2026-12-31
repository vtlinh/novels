package dev.vtlinh.noveldownloader

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset

/* Reading raw bytes, shared by everything that opens a book file or a
   picture. Numbers are big-endian, as Kindle files and PNGs store them. */
internal object BookBytes {

    /* The largest picture kept from a book or fetched for its cover. */
    const val MAX_PICTURE = 6 * 1024 * 1024

    /* What PDF and older Kindle files write their text in. */
    val WINDOWS_1252: Charset = Charset.forName("windows-1252")

    /* A stream read whole, or null once it passes `max` bytes. */
    fun readLimited(input: InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > max) return null
            out.write(buf, 0, n)
        }
    }

    fun u16(b: ByteArray, at: Int) =
        ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    fun u32(b: ByteArray, at: Int) = (u16(b, at) shl 16) or u16(b, at + 2)

    fun hasAt(b: ByteArray, at: Int, text: String): Boolean {
        if (at < 0 || at + text.length > b.size) return false
        for (i in text.indices) if (b[at + i] != text[i].code.toByte()) return false
        return true
    }

    /* Whether the bytes from `at` on start like a picture a phone can show:
       JPEG, PNG, GIF or WEBP. */
    fun isPictureAt(b: ByteArray, at: Int): Boolean =
        hasAt(b, at, "\u00FF\u00D8\u00FF") || hasAt(b, at, "\u0089PNG") || hasAt(b, at, "GIF8") ||
            (hasAt(b, at, "RIFF") && hasAt(b, at + 8, "WEBP"))

    /* The picture in a record that may carry some bytes ahead of it, or null.
       Compared in place and copied once: copying the rest of the record at
       each offset cost hundreds of copies of every picture. */
    fun pictureIn(b: ByteArray): ByteArray? {
        val at = (0 until minOf(b.size, 512)).firstOrNull { isPictureAt(b, it) } ?: return null
        return if (at == 0) b else b.copyOfRange(at, b.size)
    }
}
