package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

class OldFormatsTest {

    @Test fun `each shape of chapter name is counted under its own kind`() {
        val files = listOf(
            "Chapter 1.txt", "Chapter 2.txt.gz", "Chapter 0.txt", "Chapter 70-71.txt.gz",
            "Chapter 9 (unlisted).txt", "Chapter 12 - Hoan chinh van.txt", "Chapter 0 - Mo dau.txt",
            "cover.jpg", "part~Chapter 3.txt", "Chapter 4.txt.gz.part",
        )
        assertEquals(
            mapOf("plain" to 2, "zero" to 1, "range" to 1, "parked" to 1, "titled" to 2),
            OldFormats.names(files),
        )
    }

    @Test fun `a chapter kept both loose and compressed counts once`() {
        assertEquals(mapOf("plain" to 1), OldFormats.names(listOf("Chapter 5.txt", "Chapter 5.txt.gz")))
    }
}
