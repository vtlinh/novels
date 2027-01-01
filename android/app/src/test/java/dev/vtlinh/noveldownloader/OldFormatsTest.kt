package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    private fun unclaimed(
        guess: Map<String, String>,
        recorded: Set<String> = emptySet(),
        onDisk: Set<String> = setOf("Than Y", "Heaven s Path", "documents"),
        owners: Map<String, String> = emptyMap(),
    ) = OldFormats.unclaimedFolders(guess, recorded, onDisk, owners::get)

    @Test fun `a folder nobody else claims is the novel's own`() {
        val guess = mapOf("than-y" to "Than Y")
        assertEquals(guess, unclaimed(guess))
        assertEquals(guess, unclaimed(guess, owners = mapOf("Than Y" to "than-y")))
        /* the folder scan spells a slug its own way */
        val drift = mapOf("heavens-path" to "Heaven s Path")
        assertEquals(drift, unclaimed(drift, owners = mapOf("Heaven s Path" to "heaven-s-path")))
    }

    @Test fun `a folder that may be another novel's is never recorded`() {
        val guess = mapOf("than-y" to "Than Y")
        assertEquals(emptyMap<String, String>(), unclaimed(guess, recorded = setOf("Than Y")))
        assertEquals(emptyMap<String, String>(), unclaimed(guess, owners = mapOf("Than Y" to "than-y-2")))
        assertEquals(emptyMap<String, String>(), unclaimed(guess, onDisk = emptySet()))
        assertEquals(emptyMap<String, String>(), unclaimed(guess + ("than-y-2" to "Than Y")))
        assertEquals(emptyMap<String, String>(), unclaimed(mapOf("documents" to "documents")))
    }

    @Test fun `only a documents folder that is surely ours is renamed`() {
        val ours = listOf("Note.txt" to false, "Other.txt.gz" to false)
        assertTrue(OldFormats.mayRenameDocuments(listOf("A novel", "documents"), ours))
        assertFalse(OldFormats.mayRenameDocuments(listOf("Documents"), ours))
        assertFalse(OldFormats.mayRenameDocuments(listOf("documents", "novel-documents"), ours))
        assertFalse(OldFormats.mayRenameDocuments(listOf("documents"), ours + ("tax.pdf" to false)))
        assertFalse(OldFormats.mayRenameDocuments(listOf("documents"), ours + ("old.txt" to true)))
        assertFalse(OldFormats.mayRenameDocuments(listOf("documents"), emptyList()))
    }

    @Test fun `a folder is the novel's when one of its saved chapters is inside`() {
        val inside = listOf("primary:Novels/Than Y/Chapter 1.txt.gz", "primary:Novels/Than Y/Chapter 2.txt")
        assertTrue(OldFormats.holdsAny(inside, listOf("primary:Novels/Than Y/Chapter 1.txt")))
        assertTrue(OldFormats.holdsAny(inside, listOf("primary:Novels/Than Y/Chapter 2.txt")))
        assertFalse(OldFormats.holdsAny(inside, listOf("primary:Novels/Another/Chapter 1.txt")))
        assertFalse(OldFormats.holdsAny(inside, emptyList()))
    }
}
