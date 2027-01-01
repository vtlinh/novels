package dev.vtlinh.noveldownloader

import org.json.JSONArray
import org.json.JSONObject

/* A cover for a book added from a file, rather than downloaded from a site.

   The picture inside the file is that book's cover. An ISBN names one
   edition, and Open Library will return that edition's image. The title
   and author are the fallback, and the hit has to be the same book —
   "Dune" must not receive the cover of "Dune Messiah". */
object BookCover {

    data class Identity(val title: String, val author: String, val isbn: String?)

    /* The cover host asked us to slow down. The caller should not record
       "this book has no cover" — the lookup simply didn't finish. */
    class Throttle : Exception()

    enum class QueryKind { IMAGE, OPEN_LIBRARY, GOOGLE }

    data class Query(val url: String, val kind: QueryKind)

    /* Remembered when a lookup finished and found nothing, so opening the
       library does not ask again for a book that has no cover. */
    const val MISS_PREFIX = "coverMiss:"

    /* Imported novels are ordinary library rows. The other half of adding a
       file marks them with this URL (and this slug prefix) so a status check
       does not go looking for them on a site. The same mark says the cover,
       if there is one, has to come from the file or from a search. */
    fun needsLookup(url: String, slug: String, title: String): Boolean =
        usableTitle(title).isNotEmpty() &&
            (ImportedBook.addedFromPhone(url) || slug.startsWith("import-"))

    /* Title, author, and ISBN stored in the file. The file name stands in
       for a title only when the file really is one of these formats and
       its own details have none. */
    fun identity(bytes: ByteArray, displayName: String): Identity? = try {
        val stored = when (ImportedBook.formatOf(bytes, displayName)) {
            ImportedBook.Format.EPUB -> epubIdentity(bytes)
            ImportedBook.Format.KINDLE -> kindleIdentity(bytes)
            ImportedBook.Format.PDF -> Identity("", "", null)
            null -> null
        }
        stored?.copy(title = stored.title.ifEmpty { usableTitle(ImportedBook.fallbackTitle(displayName)) })
            ?.takeIf { it.title.isNotEmpty() || it.isbn != null }
    } catch (e: Exception) {
        null
    }

    /* The pictures inside an EPUB or a Kindle file that may be its cover,
       best first. */
    fun embedded(bytes: ByteArray, displayName: String): List<ByteArray> = try {
        when (ImportedBook.formatOf(bytes, displayName)) {
            ImportedBook.Format.EPUB -> epubCovers(bytes)
            ImportedBook.Format.KINDLE -> kindleCovers(bytes)
            else -> emptyList()
        }
    } catch (e: Exception) {
        emptyList()
    }

    /* Where to ask, best first. An ISBN is one edition. The title search
       is there for a file that has no ISBN, and as a second try when that
       edition has no picture. */
    fun queries(id: Identity): List<Query> {
        val title = usableTitle(id.title)
        val author = id.author.trim()
        val out = ArrayList<Query>()
        val isbn = id.isbn?.takeIf { validIsbn(it) }
        if (isbn != null) {
            out.add(Query(
                "https://covers.openlibrary.org/b/isbn/$isbn-L.jpg?default=false",
                QueryKind.IMAGE,
            ))
        }
        if (titleSearchable(title, author)) {
            val t = java.net.URLEncoder.encode(title.take(180), "UTF-8")
            val a = if (author.isBlank()) ""
            else "&author=" + java.net.URLEncoder.encode(author.take(120), "UTF-8")
            out.add(Query(
                "https://openlibrary.org/search.json?title=$t$a&fields=title,author_name,cover_i&limit=5",
                QueryKind.OPEN_LIBRARY,
            ))
        }
        if (isbn != null) {
            out.add(Query(
                "https://www.googleapis.com/books/v1/volumes?q=isbn:$isbn&maxResults=5",
                QueryKind.GOOGLE,
            ))
        }
        if (titleSearchable(title, author)) {
            val q = buildString {
                append("intitle:\"")
                append(title.replace("\"", "").take(180))
                append('"')
                if (author.isNotBlank()) {
                    append(" inauthor:\"")
                    append(author.replace("\"", "").take(120))
                    append('"')
                }
            }
            val enc = java.net.URLEncoder.encode(q, "UTF-8")
            out.add(Query(
                "https://www.googleapis.com/books/v1/volumes?q=$enc&maxResults=5",
                QueryKind.GOOGLE,
            ))
        }
        return out
    }

    /* The large cover URL for the one search hit that is this book, or null. */
    fun openLibraryCover(json: String, id: Identity): String? {
        val title = usableTitle(id.title)
        if (!titleSearchable(title, id.author)) return null
        var best: Hit? = null
        for (o in objects(json, "docs")) {
            val cover = o.optLong("cover_i")
            if (cover <= 0L || cover > 2_000_000_000L) continue
            val got = o.text("title") ?: continue
            val authors = o.strings("author_name")
            if (!titleOk(title, got) || !authorOk(id.author, authors)) continue
            val hit = Hit(got, cover)
            val current = best
            if (current == null || betterTitle(got, current.title, title)) best = hit
        }
        val idNum = best?.cover ?: return null
        return "https://covers.openlibrary.org/b/id/$idNum-L.jpg?default=false"
    }

    /* Image URLs from a Google Books volumes response, best first. A larger
       picture is requested when the URL is one of their thumbnails, and the
       thumbnail itself stays as a fallback — the larger size sometimes 404s. */
    fun googleCovers(json: String, id: Identity): List<String> {
        val title = usableTitle(id.title)
        val loose = !titleSearchable(title, id.author)
        var bestUrl: String? = null
        var bestRank = Int.MAX_VALUE
        var bestLen = Int.MAX_VALUE
        for (item in objects(json, "items")) {
            val info = item.optJSONObject("volumeInfo") ?: continue
            val got = info.text("title") ?: continue
            val authors = info.strings("authors")
            if (!loose && (!titleOk(title, got) || !authorOk(id.author, authors))) continue
            val links = info.optJSONObject("imageLinks") ?: continue
            val url = COVER_KEYS.firstNotNullOfOrNull { links.text(it) } ?: continue
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            /* An ISBN search has no title to grade the hits by. The first
               picture is that edition. */
            if (loose) {
                bestUrl = url
                break
            }
            val rank = if (norm(got) == norm(title)) 0 else 1
            if (rank < bestRank || (rank == bestRank && got.length < bestLen)) {
                bestRank = rank
                bestLen = got.length
                bestUrl = url
            }
        }
        return bestUrl?.let { enlarge(it) } ?: emptyList()
    }

    /* The queries, in order, until one finds the book's cover. `get` returns
       the response body, or null when that URL has nothing. It may throw
       [Throttle]. */
    fun resolve(id: Identity, isCover: (ByteArray) -> Boolean, get: (String) -> ByteArray?): ByteArray? {
        for (q in queries(id)) {
            val body = get(q.url) ?: continue
            val pictures = when (q.kind) {
                QueryKind.IMAGE -> if (isCover(body)) return body else continue
                QueryKind.OPEN_LIBRARY -> listOfNotNull(openLibraryCover(decode(body), id))
                QueryKind.GOOGLE -> googleCovers(decode(body), id)
            }
            pictures.firstNotNullOfOrNull { url -> get(url)?.takeIf(isCover) }?.let { return it }
        }
        return null
    }

    fun isbnOf(raw: String): String? {
        val found = ArrayList<String>()
        val sb = StringBuilder()
        fun flush() {
            val s = sb.toString()
            if ((s.length == 10 || s.length == 13) && validIsbn(s)) found.add(s)
            sb.clear()
        }
        for (c in raw) {
            when {
                c.isDigit() -> sb.append(c)
                (c == 'X' || c == 'x') && sb.length == 9 -> sb.append('X')
                c == '-' || c == ' ' || c == '\u00a0' -> {}
                else -> flush()
            }
        }
        flush()
        return found.firstOrNull { it.length == 13 } ?: found.firstOrNull()
    }

    private data class Hit(val title: String, val cover: Long)

    /* An exact title beats a subtitle match. Two subtitle matches: the
       shorter catalog title is the closer one. */
    private fun betterTitle(got: String, than: String, want: String): Boolean {
        val exact = norm(got) == norm(want)
        val thanExact = norm(than) == norm(want)
        if (exact != thanExact) return exact
        return got.length < than.length
    }

    private val COVER_KEYS = listOf(
        "extraLarge", "large", "medium", "small", "thumbnail", "smallThumbnail",
    )
    private val GENERIC = setOf(
        "document", "documents", "book", "books", "untitled", "unknown",
        "scan", "file", "download", "downloads",
    )
    private val AUTHOR_SUFFIX = setOf("jr", "sr", "ii", "iii", "iv", "phd", "md")

    private fun usableTitle(title: String): String {
        val t = title.trim()
        if (t.isEmpty() || norm(t) in GENERIC) return ""
        return t
    }

    /* "It" matches too many books to search on the title alone. With an
       author, an exact title is enough. */
    private fun titleSearchable(title: String, author: String): Boolean {
        val n = norm(title)
        if (n.length >= 4) return true
        return n.length >= 2 && author.isNotBlank()
    }

    /* ---- matching ---- */

    private fun norm(s: String): String {
        val sb = StringBuilder()
        for (c in s.lowercase()) {
            if (c.isLetterOrDigit()) sb.append(c)
            else if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
        }
        return sb.toString().trim()
    }

    /* Equal titles match. A subtitle in parentheses, or after a colon or
       dash, matches. A longer different title does not: "Dune" is not
       "Dune Messiah". */
    private fun titleOk(want: String, got: String): Boolean {
        val w = want.trim()
        val g = got.trim()
        if (w.isEmpty() || g.isEmpty()) return false
        if (w.equals(g, ignoreCase = true) || norm(w) == norm(g)) return true
        if (g.length > w.length && g.startsWith(w, ignoreCase = true) && subtitleAfter(g, w.length)) return true
        if (w.length > g.length && w.startsWith(g, ignoreCase = true) && subtitleAfter(w, g.length)) return true
        return false
    }

    private fun subtitleAfter(longer: String, at: Int): Boolean {
        var i = at
        while (i < longer.length && longer[i].isWhitespace()) i++
        if (i >= longer.length) return true
        return longer[i] == ':' || longer[i] == '(' || longer[i] == '[' ||
            longer[i] == '-' || longer[i] == ',' || longer[i] == '—'
    }

    /* The last real word of the author has to show up in the catalog name.
       "Ursula K. Le Guin" and "Le Guin, Ursula K." both carry "guin". */
    private fun authorOk(want: String, names: List<String>): Boolean {
        if (want.isBlank()) return true
        val tokens = norm(want).split(' ').filter { it.length >= 3 && it !in AUTHOR_SUFFIX }
        val last = tokens.lastOrNull() ?: return true
        return norm(names.joinToString(" ")).contains(last)
    }

    private fun enlarge(url: String): List<String> {
        var u = url.trim()
        if (u.startsWith("http://")) u = "https://" + u.removePrefix("http://")
        if (!u.startsWith("https://")) return emptyList()
        val bigger = u.replace("zoom=1", "zoom=3").replace("edge=curl", "edge=none")
        return if (bigger == u) listOf(u) else listOf(bigger, u)
    }

    /* ---- the book file ---- */

    private fun epubIdentity(bytes: ByteArray): Identity? {
        val epub = ImportedBook.openEpub(bytes) { false } ?: return null
        return Identity(
            epub.text("title"),
            epub.text("creator"),
            epub.texts("identifier").firstNotNullOfOrNull { isbnOf(it) },
        )
    }

    private fun kindleIdentity(bytes: ByteArray): Identity? {
        val file = KindleFile.open(bytes) ?: return null
        val header = file.header(0) ?: return null
        return Identity(header.title.ifEmpty { file.name }, header.author, isbnOf(header.isbn))
    }

    /* The pictures the package calls its cover, in either of the two ways it
       can, then any whose name says so. */
    private fun epubCovers(bytes: ByteArray): List<ByteArray> {
        val epub = ImportedBook.openEpub(bytes) { false } ?: return emptyList()
        val pictures = epub.items.filter {
            it.media.startsWith("image/") || ImportedBook.isImageName(it.href.lowercase())
        }
        val named = epub.opf.allElements
            .firstOrNull { ImportedBook.isNamed(it, "meta") && it.attr("name").equals("cover", ignoreCase = true) }
            ?.attr("content")
        val covers = pictures.filter { it.isCover } + pictures.filter { it.id == named } + pictures.filter {
            it.id.contains("cover", ignoreCase = true) ||
                it.href.substringAfterLast('/').contains("cover", ignoreCase = true)
        }
        val paths = covers.map { epub.pathOf(it.href).lowercase() }.distinct()
        val files = ImportedBook.readZip(bytes) { it.lowercase() in paths }.mapKeys { it.key.lowercase() }
        return paths.mapNotNull { files[it] }
    }

    /* The record the header names, or the first picture when it names none;
       then the smaller copy kept for a list. */
    private fun kindleCovers(bytes: ByteArray): List<ByteArray> {
        val file = KindleFile.open(bytes) ?: return emptyList()
        val header = file.header(0) ?: return emptyList()
        return listOf(maxOf(header.cover, 0), header.thumbnail).mapNotNull { file.picture(header, it) }
    }

    /* ---- the two cover responses ---- */

    /* the objects listed under `key`; empty when the reply is not JSON */
    private fun objects(json: String, key: String): List<JSONObject> {
        if (json.length > 2_000_000) return emptyList()
        val list = try { JSONObject(json).optJSONArray(key) } catch (e: Exception) { null }
        return list.items().filterIsInstance<JSONObject>()
    }

    private fun JSONArray?.items(): List<Any> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) }

    private fun JSONObject.text(key: String): String? = opt(key) as? String

    private fun JSONObject.strings(key: String): List<String> =
        text(key)?.let { listOf(it) } ?: optJSONArray(key).items().filterIsInstance<String>()

    private fun decode(b: ByteArray): String =
        b.toString(Charsets.UTF_8).trimStart { it.isWhitespace() || it == '\uFEFF' }

    private fun validIsbn(s: String): Boolean = when (s.length) {
        13 -> s.all { it.isDigit() } && (s.startsWith("978") || s.startsWith("979")) && isbn13(s)
        10 -> s.take(9).all { it.isDigit() } && (s[9].isDigit() || s[9] == 'X') && isbn10(s)
        else -> false
    }

    private fun isbn13(s: String): Boolean {
        var sum = 0
        for (i in 0 until 12) sum += (s[i] - '0') * (if (i % 2 == 0) 1 else 3)
        val check = (10 - (sum % 10)) % 10
        return check == s[12] - '0'
    }

    private fun isbn10(s: String): Boolean {
        var sum = 0
        for (i in 0 until 9) sum += (s[i] - '0') * (10 - i)
        val last = if (s[9] == 'X') 10 else s[9] - '0'
        return (sum + last) % 11 == 0
    }
}
