package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadEngineTest {

    private fun line(paused: Boolean) = DownloadEngine.progressLine(12, 300, 11, 1, paused, " · 3.4/s")

    @Test
    fun `a download waiting for its site says so instead of its speed`() {
        assertEquals("12/300 done (11 saved, 1 failed) · 3.4/s", line(paused = false))
        assertEquals(
            "12/300 done (11 saved, 1 failed) · waiting — the site asked to slow down",
            line(paused = true),
        )
    }
}
