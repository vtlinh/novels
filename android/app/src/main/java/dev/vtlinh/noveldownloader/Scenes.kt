package dev.vtlinh.noveldownloader

/* The names a chapter and its picture go by: on Slack {sha256}.txt, the
   SHA-256 of the unzipped UTF-8 bytes and nothing else, and on the phone a
   picture under scenes/ named for the chapter. */
object Scenes {

    const val DIR = "scenes"

    /* SHA-256 of the chapter bytes we upload, nothing else — no slug,
       prefix, or comment. Slack filename is that hex + ".txt". */
    fun contentHash(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun slackFileName(text: String) = contentHash(text) + ".txt"

    /* Pictures are named by position, and a renumbered listing moves the
       chapter row without renaming its picture — so the name this position
       gives can still be the picture of the chapter that moved away.
       Writing there deletes it first; step to a numbered name instead. */
    fun freeImageName(filename: String, ext: String, heldByOther: (String) -> Boolean): String {
        val base = chapterStem(filename)
        var name = "$base$ext"
        var n = 2
        while (heldByOther(name)) name = "$base (${n++})$ext"
        return name
    }

    private val numberedRe = Regex("""(.*) \((\d+)\)""")

    /* The picture files that go by one chapter's name, "Chapter 5.webp" and
       "Chapter 5 (2).webp", wherever there is more than one. The plain name
       comes first, then by number. */
    fun sharingAName(files: Collection<String>): List<List<String>> =
        files.filter { it.startsWith("Chapter ") && chapterNumber(it) != null && isSceneFile(it) && !it.endsWith(".json") }
            .map { file ->
                val stem = chapterStem(file)
                val numbered = numberedRe.matchEntire(stem)
                Triple(file, numbered?.groupValues?.get(1) ?: stem, numbered?.groupValues?.get(2)?.toIntOrNull() ?: 0)
            }
            .groupBy { it.second }.values
            .filter { it.size > 1 }
            .map { group -> group.sortedWith(compareBy({ it.third }, { it.first })).map { it.first } }

    /* "Chapter 12.png" / "Chapter 12.txt" → "Chapter 12". Auto-generate
       reads the number so every-X-from-Y can pick the right files. */
    fun chapterStem(filename: String): String {
        var n = filename.removeSuffix(".gz")
        for (ext in listOf(".png", ".jpg", ".jpeg", ".webp", ".json", ".txt")) {
            if (n.endsWith(ext, ignoreCase = true)) {
                n = n.dropLast(ext.length)
                break
            }
        }
        return n
    }

    private val chapterNumberRe = Regex("""Chapter (\d+)""", RegexOption.IGNORE_CASE)

    fun chapterNumber(filename: String): Int? =
        chapterNumberRe
            .find(chapterStem(filename))?.groupValues?.get(1)?.toIntOrNull()

    fun isSceneFile(name: String): Boolean {
        val n = name.removeSuffix(".gz").lowercase()
        return n.endsWith(".json") || n.endsWith(".png") || n.endsWith(".jpg") ||
            n.endsWith(".jpeg") || n.endsWith(".webp")
    }
}
