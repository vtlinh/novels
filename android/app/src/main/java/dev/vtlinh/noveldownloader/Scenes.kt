package dev.vtlinh.noveldownloader

/* Slack upload names and leftover scenes/ files.

   A posted chapter is {sha256}.txt — SHA-256 of the unzipped UTF-8
   bytes, nothing else. Storage still counts a scenes/ folder if one
   exists from an older build. */
object Scenes {

    const val DIR = "scenes"

    fun chapterBase(filename: String): String {
        val noGz = filename.removeSuffix(".gz")
        return if (noGz.endsWith(".txt", ignoreCase = true)) noGz.dropLast(4) else noGz
    }

    /* SHA-256 of the chapter bytes we upload, nothing else — no slug,
       prefix, or comment. Slack filename is that hex + ".txt". */
    fun contentHash(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            if (v < 16) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }

    fun slackFileName(text: String) = contentHash(text) + ".txt"
    fun slackImageName(hash: String) = hash + ".png"
    fun imageName(filename: String) = chapterBase(filename) + ".png"

    /* Pictures are named by position, and a renumbered listing moves the
       chapter row without renaming its png — so the name this position
       gives can still be the picture of the chapter that moved away.
       Writing there deletes it first; step to a numbered name instead. */
    fun freeImageName(filename: String, heldByOther: (String) -> Boolean): String {
        val base = chapterBase(filename)
        var name = "$base.png"
        var n = 2
        while (heldByOther(name)) name = "$base (${n++}).png"
        return name
    }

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
