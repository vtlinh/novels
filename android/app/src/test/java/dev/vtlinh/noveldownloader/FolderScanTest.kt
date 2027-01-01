package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderScanTest {

    private fun home(slug: String, dir: String, title: String = dir) = FolderScan.Home(slug, dir, title)

    private val viet = "Freud Cua Anh Ay Mong Tieu Nhi"
    private val english = "His Freud The Dream of Xiao Er (Freud Cua Anh Ay Mong Tieu Nhi)"

    @Test fun `a novel is in the folder on record for it`() {
        val owners = FolderScan.owners(
            setOf("Coiling Dragon", "Thang Tu On Hoa - Mong Tieu Nhi"),
            listOf(home("coiling-dragon", "Coiling Dragon")),
        )
        assertEquals(mapOf("Coiling Dragon" to "coiling-dragon"), owners)
    }

    @Test fun `a second folder of the same book belongs to nobody`() {
        val slug = FolderScan.slugOf(viet)
        assertEquals(slug, FolderScan.slugOf(english))
        for (dirs in listOf(linkedSetOf(viet, english), linkedSetOf(english, viet))) {
            /* not by its slug, and not by its title either */
            assertEquals(mapOf(english to slug), FolderScan.owners(dirs, listOf(home(slug, english))))
            assertEquals(mapOf(viet to slug), FolderScan.owners(dirs, listOf(home(slug, viet, title = english))))
        }
    }

    @Test fun `a novel whose folder was renamed is found once`() {
        val path = home("library-of-heavens-path", "Gone", title = "Gone")
        assertEquals(
            mapOf("Library of Heaven s Path" to path.slug),
            FolderScan.owners(linkedSetOf("Library of Heaven s Path", "Library of Heaven-s Path"), listOf(path)),
        )
        /* the title is the better proof, whichever folder comes first */
        val titled = home(FolderScan.slugOf(viet), "Gone", title = english)
        assertEquals(mapOf(english to titled.slug), FolderScan.owners(linkedSetOf(viet, english), listOf(titled)))
    }

    @Test fun `a name a novel on record may go by is wanted`() {
        val homes = listOf(home(FolderScan.slugOf(viet), viet, title = "His Freud"))
        for (name in listOf(english, viet, "His Freud")) assertEquals(name, true, FolderScan.wanted(name, homes))
        assertEquals(false, FolderScan.wanted("Coiling Dragon", homes))
    }

    @Test fun `each folder gets a slug of its own`() {
        val taken = HashSet<String>()
        fun next(name: String) = FolderScan.freeSlug(name, taken).also { taken.add(Ownership.normKey(it)) }
        assertEquals("freud-cua-anh-ay-mong-tieu-nhi", next(viet))
        assertEquals("folder-his-freud-the-dream-of-xiao-er-freud-cua-anh-ay-mong-tieu-nhi", next(english))
        assertEquals("folder-freud-cua-anh-ay-mong-tieu-nhi", next("Freud Cua Anh Ay - Mong Tieu Nhi"))
        /* a name without a single Latin letter still has to show */
        assertEquals("folder-novel", next("凡人修仙传"))
        assertEquals("folder-novel-2", next("仙逆"))
    }
}
