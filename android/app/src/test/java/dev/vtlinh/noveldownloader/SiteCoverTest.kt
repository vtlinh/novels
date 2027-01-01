package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class SiteCoverTest {

    private val picture = "picture".toByteArray()

    private fun first(vararg answers: Pair<String, () -> ByteArray>): ByteArray {
        val by = answers.toMap()
        return SiteCover.firstPicture(answers.map { it.first }, { it === picture }) { by.getValue(it)() }
    }

    /* truyenfull.live's link-preview address: a normal answer, nothing in it */
    @Test
    fun `an empty file falls through to the next address`() {
        assertSame(picture, first("a" to { ByteArray(0) }, "b" to { picture }))
    }

    @Test
    fun `a refused address falls through to the next`() {
        assertSame(picture, first("a" to { throw IOException("HTTP 403") }, "b" to { picture }))
    }

    @Test
    fun `when no address serves a picture the reason is kept`() {
        val e = assertThrows(IOException::class.java) {
            first("a" to { ByteArray(0) }, "b" to { throw IOException("HTTP 404") })
        }
        assertEquals("HTTP 404", e.message)
    }
}
