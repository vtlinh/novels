package dev.vtlinh.noveldownloader

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* The records a copied library folder is restored from, against a real
   SQLite: what the app would run on a phone, from one database through the
   saved file's into another. */
class SavedLibraryTest {

    private class Jdbc(val c: Connection) : SavedLibrary.Db {
        override fun columns(table: String): List<String> {
            val out = ArrayList<String>()
            rows("PRAGMA table_info($table)") { out.add(it[1] as String) }
            return out
        }

        override fun rows(sql: String, vararg args: String, row: (List<Any?>) -> Unit) =
            c.prepareStatement(sql).use { s ->
                args.forEachIndexed { i, a -> s.setString(i + 1, a) }
                s.executeQuery().use { r -> while (r.next()) row(List(r.metaData.columnCount) { r.getObject(it + 1) }) }
            }

        override fun exec(sql: String, vararg args: Any?) = c.prepareStatement(sql).use { s ->
            args.forEachIndexed { i, a -> s.setObject(i + 1, a) }
            s.execute()
            Unit
        }

        override fun transaction(work: () -> Unit) = work()
    }

    private fun empty() = Jdbc(DriverManager.getConnection("jdbc:sqlite::memory:"))
    private fun app() = empty().also { db -> Schema.create { db.exec(it) } }

    private fun Jdbc.all(table: String, cols: String = "*", where: String = "1"): List<List<Any?>> {
        val out = ArrayList<List<Any?>>()
        rows("SELECT $cols FROM $table WHERE $where ORDER BY 1,2") { out.add(it) }
        return out
    }

    private val here = "content://phone-a/tree/primary%3ANovels"
    private val hereRoot = "primary:Novels"
    private val there = "content://phone-b/tree/1234-ABCD%3ABooks%2FMine"
    private val thereRoot = "1234-ABCD:Books/Mine"

    private fun library() = app().apply {
        exec(
            "INSERT INTO novels(folder,slug,url,title,started,total,dir_name,translate,last_read,disk_bytes,disk_stamp_dir,site_rating) " +
                "VALUES(?,'sky','https://x/sky','Sky',5,2,'Sky (sky)',1,77,999,'primary:Novels/Sky (sky)',8.5)", here,
        )
        exec("INSERT INTO novels(folder,slug,url,title) VALUES('content://old','gone','u','Gone')")
        exec(
            "INSERT INTO chapters(folder,slug,filename,uri,url,image,image_alt) " +
                "VALUES(?,'sky','Chapter 1.txt','content://phone-a/1','https://x/1',?,'a hill')",
            here, "$hereRoot/Sky (sky)/scenes/Chapter 1.webp",
        )
        exec("INSERT INTO chapters(folder,slug,filename,uri,url,image) VALUES(?,'sky','Chapter 2.txt','content://phone-a/2','https://x/2','Chapter 2.png')", here)
        exec("INSERT INTO chapter_picture(folder,slug,chapter,ord,image) VALUES(?,'sky','Chapter 1.txt',0,?)", here, "$hereRoot/Sky (sky)/scenes/Chapter 1.webp")
        exec("INSERT INTO chapter_order VALUES(?,'sky','Chapter 1.txt',0)", here)
        exec("INSERT INTO names VALUES(?,'sky','Thiên','Tian')", here)
        exec("INSERT INTO titles VALUES(?,'sky','The Sky')", here)
        exec("INSERT INTO folder_owner VALUES(?,'Sky (sky)','sky')", here)
        exec("INSERT INTO pending_batches VALUES('b1',?,'sky','[]','[]',9,0,NULL)", here)
        exec("INSERT INTO chlist VALUES(?,'sky',0,'Chapter 1.txt','primary:Novels/x','')", here)
    }

    private fun saved(from: Jdbc = library()) = empty().also { SavedLibrary.save(from, it, here, hereRoot) }

    private fun everyValue(db: Jdbc): List<String> {
        val tables = ArrayList<String>()
        db.rows("SELECT name FROM sqlite_master WHERE type='table'") { tables.add(it[0] as String) }
        return tables.flatMap { db.all(it).flatten() }.map { it.toString() }
    }

    @Test
    fun `nothing in the saved file says where the folder was`() {
        for (v in everyValue(saved())) {
            assertFalse(v, v.startsWith("content://") || v.startsWith("primary:"))
        }
    }

    @Test
    fun `a library copied to another phone is back under its new folder`() {
        val b = app()
        assertEquals(1, SavedLibrary.restore(saved(), b, there, thereRoot))
        assertEquals(
            listOf(listOf<Any?>(there, "https://x/sky", "Sky (sky)", 1, 77, 2, 8.5, -1, "")),
            b.all("novels", "folder,url,dir_name,translate,last_read,total,site_rating,disk_bytes,disk_stamp_dir"),
        )
        assertEquals(
            listOf(
                listOf<Any?>("Chapter 1.txt", "", "https://x/1", "$thereRoot/Sky (sky)/scenes/Chapter 1.webp", "a hill"),
                listOf<Any?>("Chapter 2.txt", "", "https://x/2", "Chapter 2.png", ""),
            ),
            b.all("chapters", "filename,uri,url,image,image_alt"),
        )
        assertEquals("$thereRoot/Sky (sky)/scenes/Chapter 1.webp", b.all("chapter_picture", "image,ord")[0][0])
        for (table in listOf("names", "titles", "folder_owner", "pending_batches", "chapter_order")) {
            assertEquals(table, 1, b.all(table).size)
        }
        assertEquals(emptyList<Any>(), b.all("chlist"))
    }

    @Test
    fun `restoring twice is the same as once`() {
        val b = app()
        val file = saved()
        SavedLibrary.restore(file, b, there, thereRoot)
        val once = SavedLibrary.TABLES.map { b.all(it) }
        SavedLibrary.restore(file, b, there, thereRoot)
        assertEquals(once, SavedLibrary.TABLES.map { b.all(it) })
    }

    @Test
    fun `what is already here stays unless the folder knows better`() {
        val b = app()
        b.exec("INSERT INTO novels(folder,slug,url,title) VALUES(?,'mine','u','Mine')", there)
        b.exec("INSERT INTO names VALUES(?,'sky','Long','Dragon')", there)
        b.exec("INSERT INTO chapters(folder,slug,filename,url) VALUES(?,'sky','Chapter 9.txt','https://x/1')", there)
        b.exec("INSERT INTO chapter_picture(folder,slug,chapter,ord,image) VALUES(?,'sky','Chapter 9.txt',0,'old.png')", there)
        b.exec("INSERT INTO chapters(folder,slug,filename,url,image) VALUES(?,'sky','Chapter 30.txt','https://x/30','mine.png')", there)
        b.exec("INSERT INTO novels(folder,slug,url,title) VALUES('content://other','sky','u','Other')")
        /* listed by its folder name before the saved records were read */
        b.exec("INSERT INTO novels(folder,slug,url,title,started,dir_name) VALUES(?,'sky-sky','','Sky (sky)',0,'Sky (sky)')", there)
        SavedLibrary.restore(saved(), b, there, thereRoot)
        assertEquals(listOf("mine", "sky"), b.all("novels", "slug,title", "folder='$there'").map { it[0] })
        assertEquals(listOf("Long", "Thiên"), b.all("names", "vi,en").map { it[0] })
        assertEquals(listOf("Chapter 1.txt", "Chapter 2.txt", "Chapter 30.txt"), b.all("chapters", "filename,url").map { it[0] })
        assertEquals(listOf("Chapter 1.txt"), b.all("chapter_picture", "chapter,ord").map { it[0] })
        assertEquals("Other", b.all("novels", "title,slug", "folder='content://other'")[0][0])
    }

    /* A file from an older app lacks what was added since, and one from a
       newer app holds what this one has never heard of. */
    @Test
    fun `a file with fewer or more columns is still read`() {
        val file = empty()
        file.exec("CREATE TABLE novels (slug, url, title, mood)")
        file.exec("INSERT INTO novels VALUES('sky','https://x/sky','Sky','blue')")
        file.exec("CREATE TABLE moods (slug, mood)")
        val b = app()
        assertEquals(1, SavedLibrary.restore(file, b, there, thereRoot))
        assertEquals(listOf(listOf<Any?>("sky", -1, -1)), b.all("novels", "slug,total,translate"))
    }

    @Test
    fun `a picture's path survives every kind of folder`() {
        for (root in listOf("primary:", "primary:Novels", "1234-ABCD:Books/Mine")) {
            val id = SavedLibrary.base(root) + "Sky/scenes/Chapter 1.webp"
            assertEquals("Sky/scenes/Chapter 1.webp", SavedLibrary.relative(id, root))
            assertEquals(id, SavedLibrary.absolute("Sky/scenes/Chapter 1.webp", root))
        }
        assertEquals("", SavedLibrary.relative("primary:Novels2/Sky/scenes/a.webp", "primary:Novels"))
        assertEquals("", SavedLibrary.relative("", "primary:Novels"))
    }

    /* A new table is either kept in the folder or named here as one that
       need not be. */
    @Test
    fun `every table is accounted for`() {
        val tables = HashSet<String>()
        app().rows("SELECT name FROM sqlite_master WHERE type='table'") { tables.add(it[0] as String) }
        assertEquals(tables, (SavedLibrary.TABLES + listOf("scanned", "chlist", "chapter_image")).toSet())
        assertTrue(SavedLibrary.TABLES.all { "slug" in app().columns(it) })
    }
}
