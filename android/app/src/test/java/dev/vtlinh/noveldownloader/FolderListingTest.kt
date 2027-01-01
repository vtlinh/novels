package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderListingTest {

    @Test
    fun `plain chapters are given as runs and anything else by name`() {
        val dir = FolderListing.Dir(
            "A Novel", "on record",
            listOf("Chapter 1.txt", "Chapter 3.txt.gz", "Chapter 2.txt", "Chapter 7.txt", "Chapter 8-9.txt", "cover.jpg"),
        )
        assertEquals("A Novel | on record | plain 4: 1-3,7 | other 2: Chapter 8-9.txt; cover.jpg", dir.line(200))
        assertEquals("A Novel | on record | plain 4: 1-3,7 | other 2: Chapter 8-9.txt", dir.line(1))
    }
}
