package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DocumentsTest {

    private fun f(name: String, ref: String = "id:$name", size: Long = 100L) =
        Folder.Item(name, ref, isDir = false, size = size)

    @Test
    fun `the default title carries the date the caller measured`() {
        assertEquals("Document 2026-08-20", Documents.defaultTitle("2026-08-20"))
    }

    @Test
    fun `an empty title becomes Untitled`() {
        assertEquals("Untitled", Documents.displayTitle(""))
        assertEquals("Untitled", Documents.displayTitle("   "))
    }

    @Test
    fun `a typed title is kept`() {
        assertEquals("My notes", Documents.displayTitle("My notes"))
        assertEquals("My notes", Documents.displayTitle("  My notes  "))
    }

    /* sanitize can reduce a title to nothing (all CJK, or "..."), and an
       empty filename is one the provider refuses. */
    @Test
    fun `a title that sanitises to nothing becomes Untitled`() {
        assertEquals("Untitled", Documents.stem("..."))
        assertEquals("Untitled", Documents.stem("一二三"))
        assertEquals("Untitled.txt", Documents.plainName(Documents.stem("")))
    }

    @Test
    fun `a taken stem is numbered rather than overwriting`() {
        val taken = setOf("Untitled", "Untitled (2)")
        assertEquals("Untitled (3)", Documents.freeName("Untitled", taken))
        assertEquals("Notes", Documents.freeName("Notes", taken))
    }

    @Test
    fun `a replacement is written under a sidecar so the original name stays taken`() {
        val taken = setOf("Notes.txt", "Notes.txt.gz")
        assertEquals("Notes.saving.txt", Documents.savingPlainName("Notes.txt", taken))
        assertNotEquals("Notes.txt", Documents.savingPlainName("Notes.txt", taken))
    }

    @Test
    fun `a sidecar name already taken is numbered rather than colliding`() {
        val taken = setOf("Notes.txt", "Notes.saving.txt")
        assertEquals("Notes.saving (2).txt", Documents.savingPlainName("Notes.txt", taken))
    }

    @Test
    fun `a document saved over is not in its own way`() {
        val taken = setOf("Notes", "Diary")
        assertEquals("Notes", Documents.stemFor("Notes", "Notes", taken))
        assertEquals("Diary (2)", Documents.stemFor("Diary", "Notes", taken))
        assertEquals("Notes (2)", Documents.stemFor("Notes", null, taken))
    }

    /* Phone storage takes the two spellings for one file, so a new "notes"
       could not be saved beside "Notes", nor "notes" renamed to "Notes". */
    @Test
    fun `names that differ only in case are the same name`() {
        assertEquals("notes (2)", Documents.stemFor("notes", null, setOf("Notes")))
        assertEquals("Notes", Documents.stemFor("Notes", "notes", setOf("notes")))
        assertEquals("notes", Documents.stemFor("notes", "notes", setOf("notes", "Notes")))
    }

    /* A folder of names and texts standing in for the phone's, where a file
       named in `stuck` will not be deleted. */
    private fun saveOver(
        files: MutableMap<String, String>, old: String, name: String, stuck: String? = null, renames: Boolean = true,
    ): String = Documents.saveOver(
        old, name, "Notes.saving.txt",
        write = { it.also { files[it] = "new" } },
        delete = { plain ->
            files.keys.removeAll { (it == plain || it == "$plain.gz") && it != stuck }
            stuck?.removeSuffix(".gz") != plain
        },
        stillThere = { old in files },
        rename = { at -> renames.also { if (it) files[name] = files.remove(at)!! } },
    )

    @Test
    fun `saving over a document never leaves it without its text`() {
        val both = mapOf("Notes.txt" to "old", "Notes.txt.gz" to "older")

        var files = both.toMutableMap()
        assertEquals("notes.txt", saveOver(files, "Notes.txt", "notes.txt"))
        assertEquals(mapOf("notes.txt" to "new"), files)

        files = both.toMutableMap()
        assertEquals("the new text stays where it is", "Notes.saving.txt", saveOver(files, "Notes.txt", "Notes.txt", renames = false))
        assertEquals(mapOf("Notes.saving.txt" to "new"), files)

        files = both.toMutableMap()
        assertEquals("only an older copy would not go", "Notes.txt", saveOver(files, "Notes.txt", "Notes.txt", stuck = "Notes.txt.gz"))
        assertEquals("new", files["Notes.txt"])

        files = both.toMutableMap()
        assertThrows(IOException::class.java) { saveOver(files, "Notes.txt", "Notes.txt", stuck = "Notes.txt") }
        assertEquals("nothing was replaced", mapOf("Notes.txt" to "old"), files)
    }

    @Test
    fun `a loose document wins over its compressed twin`() {
        val items = Documents.resolve(
            listOf(f("Notes.txt", "loose"), f("Notes.txt.gz", "archive")),
        )
        assertEquals(1, items.size)
        assertEquals("Notes", items[0].title)
        assertEquals("Notes.txt", items[0].plainName)
        assertEquals("loose", items[0].ref)
    }

    @Test
    fun `a compressed document with no loose copy is still listed`() {
        val items = Documents.resolve(listOf(f("Notes.txt.gz", "archive")))
        assertEquals(1, items.size)
        assertTrue(Zips.isGzRef(items[0].ref))
        assertEquals("Notes.txt", items[0].plainName)
    }

    /* The stub an interrupted uncompress leaves behind must not hide the
       .gz that still holds the only copy. */
    @Test
    fun `an empty loose file does not beat a compressed copy`() {
        val items = Documents.resolve(
            listOf(f("Notes.txt", "stub", size = 0L), f("Notes.txt.gz", "archive")),
        )
        assertEquals(1, items.size)
        assertTrue(Zips.isGzRef(items[0].ref))
    }

    @Test
    fun `half-written parts and foreign files are not documents`() {
        val items = Documents.resolve(
            listOf(
                f("part~Notes.txt"),
                f("Notes.txt.gz.part"),
                f("cover.jpg"),
                f("Chapter 1.txt"),
            ),
        )
        assertEquals(listOf("Chapter 1"), items.map { it.title })
    }

    @Test
    fun `a directory named documents is reserved in any casing`() {
        assertTrue(Documents.isReservedDir("documents"))
        assertTrue(Documents.isReservedDir("Documents"))
        assertTrue(Documents.isReservedDir("DOCUMENTS"))
        assertTrue(Documents.isReservedDir(Documents.DIR))
        assertFalse(Documents.isReservedDir("document"))
        assertFalse(Documents.isReservedDir("my documents"))
        /* CompressWalk uses isReservedDir, so the store folder stays
           out of the novel gzip pass even if it is on the owned list. */
        assertFalse(CompressWalk.includeNovelDir(Documents.DIR, setOf(Documents.DIR)))
        assertFalse(CompressWalk.includeNovelDir(Documents.LEGACY_DIR, setOf(Documents.LEGACY_DIR)))
    }

    /* THE DEFECT. isReservedDir is also true of Android's Documents folder,
       so the compress pass and the writer treated that directory as the
       pasted-text store. A shared download tree that already had one —
       notes, schoolwork, exports — had every .txt gzipped and the original
       deleted. The store is only the folder we create, plus an exact
       "documents" leftover from the first builds. */
    @Test
    fun `Android Documents is not the pasted-text store`() {
        assertFalse(Documents.isStoreDir("Documents"))
        assertFalse(Documents.isStoreDir("DOCUMENTS"))
        assertFalse(Documents.isStoreDir("document"))
        assertTrue(Documents.isStoreDir("documents"))
        assertTrue(Documents.isStoreDir(Documents.DIR))
        assertTrue(Documents.isStoreDir("Novel-Documents"))
        assertNotEquals(
            "the store name is not Android's Documents folder",
            "documents",
            Documents.DIR.lowercase(),
        )
    }

    /* A novel whose title sanitises to our folder would otherwise write its
       chapters into the documents directory — and every pasted file would
       then look like that novel's. The novel steps aside. Same for Android's
       Documents folder in a shared tree. */
    @Test
    fun `a novel is not given the documents folder name`() {
        val name = Extractor.folderName("documents", "my-book")
        assertNotEquals("documents", name.lowercase())
        assertFalse(Documents.isReservedDir(name))
        val androidDocs = Extractor.folderName("Documents", "my-book")
        assertFalse(Documents.isReservedDir(androidDocs))
        val store = Extractor.folderName(Documents.DIR, "my-book")
        assertFalse(Documents.isReservedDir(store))
    }

    @Test
    fun `stemOf ignores parts and empty names`() {
        assertEquals("Notes", Documents.stemOf("Notes.txt"))
        assertEquals("Notes", Documents.stemOf("Notes.txt.gz"))
        assertNull(Documents.stemOf("part~Notes.txt"))
        assertNull(Documents.stemOf(".txt"))
        assertNull(Documents.stemOf("cover.jpg"))
        assertTrue(Documents.isPlain("Notes.txt"))
        assertFalse(Documents.isPlain("Notes.txt.gz"))
        assertFalse(Documents.isPlain("part~Notes.txt"))
    }

    /* The documents compress pass has to sweep OUR half-written files.
       The default matcher must still refuse them — a novel folder can sit
       in a shared tree, and part~notes.txt there is the user's. */
    @Test
    fun `document parts are only ours inside the documents matcher`() {
        assertTrue(Zips.isPartName("part~Notes.txt", Documents::isPlain))
        assertFalse(Zips.isPartName("part~Notes.txt"))
        assertFalse(Zips.isPartName("movie.mp4.part", Documents::isPlain))
    }
}
