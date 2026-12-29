package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AutoInstallTest {

    private fun hold(
        onScreen: Boolean = false,
        speaking: Boolean = false,
        quietMs: Long = AutoInstall.IDLE_MS,
        editing: Boolean = false,
        downloading: Boolean = false,
        compressing: Boolean = false,
        checking: Boolean = false,
        makingPicture: Boolean = false,
    ) = AutoInstall.hold(
        onScreen, speaking, quietMs, editing, downloading, compressing, checking, makingPicture,
    )

    @Test
    fun `an app left alone takes the update`() {
        assertNull(hold())
    }

    @Test
    fun `anything still going on holds the update back`() {
        assertNotNull(hold(onScreen = true))
        assertNotNull(hold(speaking = true))
        assertNotNull(hold(quietMs = AutoInstall.IDLE_MS - 1))
        assertNotNull(hold(editing = true))
        assertNotNull(hold(downloading = true))
        assertNotNull(hold(compressing = true))
        assertNotNull(hold(checking = true))
        assertNotNull(hold(makingPicture = true))
    }

    @Test
    fun `a full log fits what the server accepts`() {
        val lines = (1..UpdateLog.MAX_LINES).joinToString("\n") {
            "12-29 03:01:%02d  Handing the update to Android 17 (from v1.53.$it, installed by Novels itself).".format(it % 60)
        }
        val sent = UpdateLog.gzip(lines)
        assertTrue(sent.size < 16 * 1024)
        assertEquals(lines, java.util.zip.GZIPInputStream(sent.inputStream()).reader().readText())
    }

    @Test
    fun `the update log keeps only its newest lines`() {
        val f = File.createTempFile("update-log", ".txt")
        try {
            for (i in 1..UpdateLog.MAX_LINES + 5) UpdateLog.append(f, "line $i")
            UpdateLog.append(f, "two\nlines")
            val kept = f.readLines()
            assertEquals(UpdateLog.MAX_LINES, kept.size)
            assertEquals("line 7", kept.first())
            assertEquals("two lines", kept.last())
        } finally {
            f.delete()
        }
    }
}
