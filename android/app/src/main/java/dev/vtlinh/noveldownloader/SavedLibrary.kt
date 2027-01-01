package dev.vtlinh.noveldownloader

/* The library's records as they are kept in the library folder: the same
   tables as the app's own database, for one folder, with nothing in them that
   depends on where that folder is. LibraryFile does the reading and writing.

   The app keeps its rows under the folder's address on this phone, and a
   picture under its own. Here the folder is left out and a picture goes by its
   path inside the folder, so the folder can be moved, renamed or copied to
   another phone. Where each chapter's file was is left out too: the app looks
   those up again.

   No Android in here, so the statements run against a real SQLite in
   SavedLibraryTest. */
object SavedLibrary {

    /* Raise this only for a change an older app would read wrongly. A new
       column or table needs nothing: each side takes what it knows. */
    const val FORMAT = 1

    interface Db {
        /* none when there is no such table */
        fun columns(table: String): List<String>
        fun rows(sql: String, vararg args: String, row: (List<Any?>) -> Unit)
        fun exec(sql: String, vararg args: Any?)
        fun transaction(work: () -> Unit)
    }

    /* Where the folder and the phone both have a row, the folder's replaces
       it. A row only the phone has stays: the glossary is paid for, and a
       chapter's page and picture can't all be worked out again. */
    val TABLES = listOf(
        "novels", "chapters", "chapter_order", "titles", "chapter_picture", "chapter_image_req",
        "names", "pending_batches", "folder_owner",
    )

    /* What is measured or looked up again on the phone it lands on. */
    private val LEFT_OUT = mapOf(
        "novels" to setOf("disk_bytes", "disk_stamp_dir", "disk_stamp_tr"),
        "chapters" to setOf("uri"),
    )

    private fun kept(db: Db, table: String) =
        db.columns(table).filter { it != "folder" && it !in LEFT_OUT[table].orEmpty() }

    private fun marks(n: Int) = List(n) { "?" }.joinToString()

    /* What a path inside the folder is added to. "primary:" is a whole
       storage, and has no slash after it. */
    internal fun base(rootId: String) = if (rootId.endsWith(":") || rootId.endsWith("/")) rootId else "$rootId/"

    /* A bare file name is already free of the folder. Any other address that
       is not a path in this folder would be a broken link elsewhere. */
    internal fun relative(image: String, rootId: String): String = when {
        image.startsWith(base(rootId)) -> image.removePrefix(base(rootId)).trimStart('/')
        '/' in image || ':' in image -> ""
        else -> image
    }

    internal fun absolute(image: String, rootId: String): String =
        if ('/' in image) base(rootId) + image else image

    /* Fills an empty database with the folder's records. Each novel is read
       in one go, so that a download at work on it can't be caught halfway,
       and the app's own database is free in between. */
    fun save(from: Db, to: Db, folder: String, rootId: String) {
        val columns = TABLES.associateWith { kept(from, it) }
        to.transaction {
            for ((table, cols) in columns) to.exec("CREATE TABLE $table (${cols.joinToString()})")
            for (slug in slugs(from, "WHERE folder=?", folder)) {
                from.transaction {
                    for ((table, cols) in columns) {
                        copy(
                            from, "SELECT ${cols.joinToString()} FROM $table WHERE folder=? AND slug=?", arrayOf(folder, slug),
                            to, table, cols,
                        ) { relative(it, rootId) }
                    }
                }
            }
        }
    }

    /* Puts a saved library on record under `folder`, and returns how many
       novels it has. Running it again changes nothing, so one cut short is
       simply run again. */
    fun restore(from: Db, to: Db, folder: String, rootId: String): Int {
        val columns = TABLES.associateWith { table ->
            val there = from.columns(table)
            kept(to, table).filter { it in there }
        }
            .filterValues { "slug" in it }
        for (table in columns.keys) from.exec("CREATE INDEX IF NOT EXISTS ${table}_slug ON $table(slug)")
        val dirs = HashMap<String, String>()
        if ("dir_name" in columns["novels"].orEmpty()) {
            from.rows("SELECT dir_name, slug FROM novels WHERE COALESCE(dir_name,'')<>''") { dirs[it[0] as String] = it[1] as String }
        }
        var novels = 0
        for (slug in slugs(from, "", tables = columns.keys)) {
            to.transaction {
                makeRoom(from, to, folder, slug, columns)
                for ((table, cols) in columns) {
                    /* never null: the code reading it expects a blank */
                    val blank = if (table == "chapters") mapOf("uri" to "") else emptyMap()
                    copy(
                        from, "SELECT ${cols.joinToString()} FROM $table WHERE slug=?", arrayOf(slug),
                        to, table, cols, mapOf("folder" to folder) + blank,
                    ) { absolute(it, rootId) }
                }
            }
            novels++
        }
        /* The Library may have listed the same folders by their names before
           the saved records got here. Those rows hold nothing but the name. */
        val guessed = ArrayList<String>()
        to.rows("SELECT slug, dir_name FROM novels WHERE folder=? AND COALESCE(url,'')='' AND COALESCE(started,0)=0", folder) {
            val owner = dirs[it[1] as? String ?: ""]
            if (owner != null && owner != it[0]) guessed.add(it[0] as String)
        }
        for (slug in guessed) to.exec("DELETE FROM novels WHERE folder=? AND slug=?", folder, slug)
        return novels
    }

    /* Drops what the phone has on the chapters that are about to come in, by
       file name or by page: a chapter may have gone by another name here, and
       would be listed twice. Its pictures go with it, or a second one of them
       would show up beside the folder's. The order is one list, so it is
       taken whole or not at all. */
    private fun makeRoom(from: Db, to: Db, folder: String, slug: String, columns: Map<String, List<String>>) {
        if ("chapter_order" in columns) {
            var listed = false
            from.rows("SELECT 1 FROM chapter_order WHERE slug=? LIMIT 1", slug) { listed = true }
            if (listed) to.exec("DELETE FROM chapter_order WHERE folder=? AND slug=?", folder, slug)
        }
        if (!columns["chapters"].orEmpty().containsAll(listOf("filename", "url"))) return
        val names = HashSet<String>()
        val pages = HashSet<String>()
        from.rows("SELECT filename, url FROM chapters WHERE slug=?", slug) { (name, page) ->
            names.add(name as String)
            (page as? String)?.takeIf { it.isNotEmpty() }?.let(pages::add)
        }
        val gone = ArrayList<String>()
        to.rows("SELECT filename, url FROM chapters WHERE folder=? AND slug=?", folder, slug) { (name, page) ->
            if (name in names || page in pages) gone.add(name as String)
        }
        for (name in gone) {
            to.exec("DELETE FROM chapters WHERE folder=? AND slug=? AND filename=?", folder, slug, name)
            for (table in DownloadStore.PICTURE_TABLES) {
                to.exec("DELETE FROM $table WHERE folder=? AND slug=? AND chapter=?", folder, slug, name)
            }
        }
    }

    private fun slugs(db: Db, where: String, vararg args: String, tables: Collection<String> = TABLES): List<String> {
        val out = java.util.TreeSet<String>()
        for (table in tables) db.rows("SELECT DISTINCT slug FROM $table $where", *args) { (it[0] as? String)?.let(out::add) }
        return out.toList()
    }

    private fun copy(
        from: Db, select: String, args: Array<String>,
        to: Db, table: String, cols: List<String>, fixed: Map<String, String> = emptyMap(),
        picture: (String) -> String,
    ) {
        val image = cols.indexOf("image")
        val all = fixed.keys + cols
        val insert = "INSERT OR REPLACE INTO $table(${all.joinToString()}) VALUES(${marks(all.size)})"
        from.rows(select, *args) { row ->
            val values = if (image < 0) row else row.mapIndexed { i, v -> if (i == image && v is String) picture(v) else v }
            to.exec(insert, *(fixed.values + values).toTypedArray())
        }
    }
}
