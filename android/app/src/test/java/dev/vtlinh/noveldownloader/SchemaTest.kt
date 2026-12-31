package dev.vtlinh.noveldownloader

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/* The database statements, run against a REAL SQLite.

   Everything else in this suite tests decisions. This one tests statements —
   and statements are where the damage is unrecoverable: a migration executes
   once per install, on the only copy of a library the user has, and there is
   no re-run. The `names` glossary in particular cannot be rebuilt from
   anything.

   resources/schema/vN.sql is what version N shipped with, written down apart
   from the code on purpose: a test that built the old shape out of the current
   code's own idea of it would agree with any bug the current code has. When
   VERSION goes up, keep the old file, add the new one, and test the step
   between them here. */
class SchemaTest {

    private fun on(c: Connection) = Schema.Exec { sql -> c.createStatement().use { it.execute(sql) } }

    private fun open() = DriverManager.getConnection("jdbc:sqlite::memory:")

    private fun sqlFor(version: Int): List<String> {
        val res = javaClass.getResourceAsStream("/schema/v$version.sql")
            ?: throw AssertionError("no captured schema for v$version")
        return res.use { it.readBytes().toString(Charsets.UTF_8) }
            .lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("--") }
            .joinToString(" ")
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /* table -> its columns, read back from SQLite itself rather than from what
       we think we asked for */
    private fun shape(c: Connection): Map<String, Set<String>> {
        val tables = ArrayList<String>()
        c.createStatement().use { s ->
            s.executeQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'",
            ).use { r -> while (r.next()) tables.add(r.getString(1)) }
        }
        return tables.associateWith { t ->
            val cols = HashSet<String>()
            c.createStatement().use { s ->
                s.executeQuery("PRAGMA table_info($t)").use { r ->
                    while (r.next()) cols.add(r.getString("name"))
                }
            }
            cols
        }
    }

    private fun fresh(): Map<String, Set<String>> {
        open().use { c ->
            Schema.create(on(c))
            return shape(c)
        }
    }

    @Test
    fun `the captured schema matches what create builds today`() {
        open().use { c ->
            for (sql in sqlFor(Schema.VERSION)) on(c).exec(sql)
            assertTrue("no tables", shape(c).isNotEmpty())
            assertEquals(fresh(), shape(c))
        }
    }

    /* A chapter's pictures follow it when it is renamed and go when it is
       removed, table by table. One left off that list shows a removed
       chapter's picture on whichever chapter is saved under its name next. */
    @Test
    fun `every table keyed by chapter is moved and removed with it`() {
        assertEquals(
            fresh().filterValues { "chapter" in it }.keys,
            DownloadStore.PICTURE_TABLES.toSet(),
        )
    }

    /* Refused, never rebuilt: rebuilding would drop the paid-for glossary. */
    @Test
    fun `a database older than the oldest supported one is refused`() {
        assertThrows(IllegalStateException::class.java) { Schema.upgrade(Schema.OLDEST - 1) }
        Schema.upgrade(Schema.OLDEST)
    }

    /* The statement every chapter save and every listing clear runs to drop
       the cached folder size: it has to reach exactly the novel named and
       leave its size reading as "not measured", or the Library goes on
       showing a size from before the folder changed. */
    @Test
    fun `forgetting a novel's disk size resets only that novel`() {
        open().use { c ->
            Schema.create(on(c))
            c.createStatement().use {
                for (slug in listOf("a", "b")) {
                    it.execute(
                        "INSERT INTO novels(folder,slug,url,title,started,total,complete," +
                            "disk_bytes,disk_stamp_dir,disk_stamp_tr) " +
                            "VALUES('f','$slug','https://site/$slug/','T',1,10,0,4096,'d1','t1')",
                    )
                }
            }
            c.prepareStatement(DownloadStore.FORGET_DISK_BYTES_SQL).use {
                it.setString(1, "f")
                it.setString(2, "a")
                it.executeUpdate()
            }
            c.createStatement().use { s ->
                s.executeQuery(
                    "SELECT slug, disk_bytes, disk_stamp_dir, disk_stamp_tr FROM novels ORDER BY slug",
                ).use { r ->
                    assertTrue(r.next())
                    assertEquals("a", r.getString(1))
                    assertEquals(-1L, r.getLong(2))
                    assertEquals("", r.getString(3))
                    assertEquals("", r.getString(4))
                    assertTrue(r.next())
                    assertEquals("b", r.getString(1))
                    assertEquals(4096L, r.getLong(2))
                    assertEquals("d1", r.getString(3))
                    assertEquals("t1", r.getString(4))
                }
            }
        }
    }
}
