package dev.vtlinh.noveldownloader

/* The database's shape, and how an older one is brought to it — with nothing
   Android in it, so the statements that actually run can be run against a real
   SQLite in a plain JVM test. Reasoning about them in place is not good enough
   for migrations: they execute once per install, on data nobody can get back,
   and they are the one part of the app a user cannot work around. */
object Schema {

    const val VERSION = 30

    /* The oldest database this build can bring up to date. The app has one
       reader, and that phone has been on 30 for a long time, so the steps from
       4 to 30 are gone. A step added here from now on needs its old shape kept
       in test/resources/schema — see SchemaTest. */
    const val OLDEST = 30

    const val CHAPTERS_TABLE =
        "CREATE TABLE chapters (" +
            "folder TEXT, slug TEXT, filename TEXT, uri TEXT, url TEXT DEFAULT '', " +
            "size INTEGER DEFAULT 0, hash TEXT DEFAULT '', " +
            /* Disk path of the chapter picture, its Slack description, and
               the Slack thread we asked for it. The reader trusts these
               columns — it does not walk scenes/. A stored thread is how
               we look up a missing png without listing the channel. */
            "image TEXT DEFAULT '', image_alt TEXT DEFAULT '', " +
            "slack_thread TEXT DEFAULT '', " +
            "PRIMARY KEY(folder, slug, filename))"
    const val NAMES_TABLE =
        "CREATE TABLE names (" +
            "folder TEXT, slug TEXT, vi TEXT, en TEXT, " +
            "PRIMARY KEY(folder, slug, vi))"
    const val PENDING_TABLE =
        "CREATE TABLE pending_batches (" +
            "batch_id TEXT PRIMARY KEY, folder TEXT, slug TEXT, " +
            "files TEXT, urls TEXT, created INTEGER, tries INTEGER, want_title TEXT)"
    const val TITLES_TABLE =
        "CREATE TABLE titles (" +
            "folder TEXT, slug TEXT, english TEXT, " +
            "PRIMARY KEY(folder, slug))"
    const val NOVELS_TABLE =
        "CREATE TABLE IF NOT EXISTS novels (" +
            "folder TEXT, slug TEXT, url TEXT, title TEXT, " +
            "started INTEGER, total INTEGER DEFAULT -1, complete INTEGER DEFAULT 0, " +
            "author TEXT DEFAULT '', disk_count INTEGER DEFAULT 0, " +
            "last_dl INTEGER DEFAULT 0, last_read INTEGER DEFAULT 0, " +
            "dir_name TEXT DEFAULT '', " +
            /* per-novel settings. `auto_dl` fetches whatever a check finds;
               `translate` is a THREE-state override of the app-wide switch
               — -1 follow it, 0 never, 1 always — because a library is
               mostly one language and the odd novel is the exception. */
            "auto_dl INTEGER DEFAULT 0, translate INTEGER DEFAULT -1, " +
            /* Where the last full read of this novel's listing ended: the
               page that held its final chapters, that page's URL, and how
               many chapters came before it. A check on a novel that is
               already fully downloaded picks up from there instead of
               paging through the whole listing again. 0 = no resume point. */
            "resume_page INTEGER DEFAULT 0, resume_url TEXT DEFAULT '', " +
            "resume_before INTEGER DEFAULT 0, " +
            /* Novel-page info shown above the chapter list. Empty until a
               download or status check has read the page; the chapter list
               also refreshes these when they are still blank. */
            "alt_names TEXT DEFAULT '', genres TEXT DEFAULT '', " +
            "source TEXT DEFAULT '', description TEXT DEFAULT '', " +
            "status_label TEXT DEFAULT '', " +
            /* On-disk size of this novel's chapter files, and the folder
               stamp taken when it was measured. -1 = unknown or stale:
               Settings walks the folder. A matching stamp skips the walk.
               Forgotten whenever this app writes chapter files, so a
               provider that reports no mtime still remeasures. */
            "disk_bytes INTEGER DEFAULT -1, " +
            "disk_stamp_dir TEXT DEFAULT '', disk_stamp_tr TEXT DEFAULT '', " +
            /* Which language TTS should speak this novel in. Empty follows
               the chapter text (Voices.detect); one of Voices.LANGS pins it. A
               library is mostly one language per site and the odd novel
               is the exception — the same shape as `translate`. */
            "tts_lang TEXT DEFAULT '', " +
            /* The user's own "this story is finished". Its own column
               because `complete` is the site's answer and every status
               check rewrites it. */
            "marked_complete INTEGER DEFAULT 0, " +
            /* The site's readers' rating, out of 10: the stars until the
               user rates it. -1 = the page has not been read since this
               column arrived, 0 = it was and prints none. */
            "site_rating REAL DEFAULT -1, " +
            "PRIMARY KEY(folder, slug))"
    /* which novel a folder NAME belongs to, so a second novel that
       sanitises onto the same name is sent elsewhere instead of writing
       over the first one's chapters */
    const val FOLDER_OWNER_TABLE =
        "CREATE TABLE IF NOT EXISTS folder_owner (" +
            "folder TEXT, name TEXT, slug TEXT, PRIMARY KEY(folder, name))"
    /* folders whose one-time root scan has been folded into the registry */
    const val SCANNED_TABLE =
        "CREATE TABLE IF NOT EXISTS scanned (folder TEXT PRIMARY KEY, at INTEGER)"
    /* the site's exact chapter order (listing-page sequence), per novel */
    const val ORDER_TABLE =
        "CREATE TABLE IF NOT EXISTS chapter_order (" +
            "folder TEXT, slug TEXT, filename TEXT, ord INTEGER, " +
            "PRIMARY KEY(folder, slug, filename))"
    /* cached resolved chapter listing (see CachedChapterList).
       Invalidated by every write to the chapter index / order, and by
       the compress pass. */
    const val CHLIST_TABLE =
        "CREATE TABLE IF NOT EXISTS chlist (" +
            "folder TEXT, slug TEXT, pos INTEGER, name TEXT, src TEXT, tr TEXT, " +
            "PRIMARY KEY(folder, slug, pos))"
    /* Slack {hash}.txt posts we are waiting on. One chapter can have
       several threads (a retry after 30 days). Rows stay until the png
       is saved — an expired wait is not a delete. */
    const val CHAPTER_IMAGE_REQ_TABLE =
        "CREATE TABLE IF NOT EXISTS chapter_image_req (" +
            "folder TEXT, slug TEXT, chapter TEXT, " +
            "hash TEXT DEFAULT '', thread_ts TEXT DEFAULT '', " +
            "started_at INTEGER DEFAULT 0, " +
            "looked INTEGER DEFAULT 0, " +
            "PRIMARY KEY(folder, slug, chapter, thread_ts))"
    /* Chapter file → image file under scenes/. Set only when the png
       is on disk, so the reader knows which chapters to draw.
       `alt` is the Slack file's Image description (alt_txt from
       files.info, or alt_text / a real title) — empty on older
       rows and on a png adopted from disk with no Slack look. */
    const val CHAPTER_IMAGE_TABLE =
        "CREATE TABLE IF NOT EXISTS chapter_image (" +
            "folder TEXT, slug TEXT, chapter TEXT, image TEXT DEFAULT '', " +
            "alt TEXT DEFAULT '', " +
            "PRIMARY KEY(folder, slug, chapter))"
    /* Every picture on a chapter, in the order it was saved. `ord` 0 is
       the picture the chapter row also points at. A chapter can have
       more than one — a book added from a file often does. */
    const val CHAPTER_PICTURE_TABLE =
        "CREATE TABLE IF NOT EXISTS chapter_picture (" +
            "folder TEXT, slug TEXT, chapter TEXT, ord INTEGER, " +
            "image TEXT DEFAULT '', alt TEXT DEFAULT '', " +
            "PRIMARY KEY(folder, slug, chapter, ord))"

    /* Somewhere to send the statements: SQLiteDatabase on a phone, JDBC in
       SchemaTest. */
    fun interface Exec {
        fun exec(sql: String)
    }

    fun create(db: Exec) {
        db.exec(CHAPTERS_TABLE)
        db.exec(NAMES_TABLE)
        db.exec(PENDING_TABLE)
        db.exec(TITLES_TABLE)
        db.exec(FOLDER_OWNER_TABLE)
        db.exec(NOVELS_TABLE)
        db.exec(SCANNED_TABLE)
        db.exec(ORDER_TABLE)
        db.exec(CHLIST_TABLE)
        db.exec(CHAPTER_IMAGE_REQ_TABLE)
        db.exec(CHAPTER_IMAGE_TABLE)
        db.exec(CHAPTER_PICTURE_TABLE)
    }

    /* Refuses a database it has no steps for rather than rebuild it: the names
       glossary is paid for and cannot be rebuilt. SQLiteOpenHelper runs this
       in a transaction, so refusing leaves the file as it was. */
    fun upgrade(oldVersion: Int) {
        check(oldVersion >= OLDEST) { "database version $oldVersion is older than $OLDEST" }
    }
}
