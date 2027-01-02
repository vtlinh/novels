package dev.vtlinh.noveldownloader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/* A PDF, EPUB, or Kindle file from the file picker, turned into the chapter
   files the reader already opens.

   Split on chapters when the file has them: an EPUB's own chapter files or
   headings, a Kindle book's headings, a PDF whose pages start a new chapter.
   When nothing marks a chapter, each page is its own piece, so the book can
   still be moved through. Pictures stay with the chapter they were in, in
   the order they appeared, and a chapter can have more than one. Bytes in,
   chapters out — BookImport does the saving. No Android in here. */
object ImportedBook {

    const val URL_MARK = "import:"

    const val CHOOSE = "Choose a PDF, EPUB, or Kindle file."
    const val EMPTY = "This file is empty."
    const val TOO_BIG = "This file is too big to add."
    const val LOCKED = "This file is locked, so it can't be added."
    const val NO_TEXT = "This file has no text to read. A photographed page won't work."
    const val KINDLE_UNSUPPORTED =
        "This Kindle file can't be read. An unlocked Kindle book, EPUB, or PDF will work."
    const val COULDNT = "Couldn't read the text in this file."
    const val SAVE = "Couldn't save it to the library."
    const val OPEN = "Couldn't open that file."

    /* What the system file picker should offer. A lot of Kindle files are
       labelled as a plain binary, so that type is included; the name and the
       bytes decide what is actually read. */
    val MIME_TYPES = arrayOf(
        "application/pdf",
        "application/epub+zip",
        "application/x-mobipocket-ebook",
        "application/vnd.amazon.ebook",
        "application/x-mobi8-ebook",
        "application/vnd.amazon.mobi8-ebook",
        "application/octet-stream",
    )

    const val MAX_BYTES = 80 * 1024 * 1024

    enum class Format { PDF, EPUB, KINDLE }

    /* One picture from the file, still in the format it was stored in
       (jpeg, png, gif, webp). `alt` is the caption written beside it. */
    data class Fig(val bytes: ByteArray, val alt: String)

    data class Chapter(
        val title: String,
        val text: String,
        val images: List<Fig> = emptyList(),
    )

    data class Book(
        val title: String,
        val author: String,
        val description: String,
        val format: Format,
        val chapters: List<Chapter>,
        val byPage: Boolean,
    )

    class CannotRead(message: String) : Exception(message)

    /* The novel's chapters came out of one book file — added from the
       phone, or downloaded whole from a site that serves files — so no
       site has a chapter list to check it against, and nothing may rename
       or tidy its chapters as if one did. */
    fun fromFile(url: String) = addedFromPhone(url) || Sites.forUrl(url)?.servesFiles == true

    /* Added from a file on the phone, so no site knows the book: its title,
       author, description and cover are the reader's to edit, and nothing else
       writes them later. */
    fun addedFromPhone(url: String) = url.startsWith(URL_MARK)

    /* Such a book's title as every screen shows it: on one line, without
       the author, who has a line of their own. */
    fun shownTitle(title: String, author: String): String =
        Extractor.stripAuthor(title.replace(Regex("\\s+"), " ").trim(), author)

    fun urlFor(format: Format) = URL_MARK + when (format) {
        Format.PDF -> "pdf"
        Format.EPUB -> "epub"
        Format.KINDLE -> "kindle"
    }

    private fun formatOf(name: String): Format? {
        val n = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
        return when {
            n.endsWith(".pdf") -> Format.PDF
            n.endsWith(".epub") -> Format.EPUB
            n.endsWith(".mobi") || n.endsWith(".prc") || n.endsWith(".azw") ||
                n.endsWith(".azw3") || n.endsWith(".azw4") || n.endsWith(".kfx") ||
                n.endsWith(".pdb") -> Format.KINDLE
            else -> null
        }
    }

    fun fallbackTitle(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        val stem = if (dot > 0) base.substring(0, dot) else base
        return stem.replace('_', ' ').replace('-', ' ')
            .replace(Regex("\\s+"), " ").trim()
            .ifEmpty { "Imported book" }
    }

    fun slugFor(title: String, fileName: String): String {
        val raw = Extractor.sanitize(title).ifEmpty { Extractor.sanitize(fallbackTitle(fileName)) }
        val stem = FolderScan.slugFrom(raw).ifEmpty { "book" }
        return "import-$stem"
    }

    /* The library treats two slugs as one novel when only punctuation
       differs, so a second copy has to differ in letters or digits. */
    fun uniqueSlug(base: String, takenNorms: Set<String>): String {
        fun free(s: String) = Ownership.normKey(s) !in takenNorms
        if (free(base)) return base
        var n = 2
        while (!free("$base-$n")) n++
        return "$base-$n"
    }

    /* "Chapter 12 - The Storm.txt". The number is the reading order — that
       is what the reader sorts on — and the title rides along after it. */
    fun chapterFileName(index: Int, title: String): String {
        val n = index + 1
        var suffix = Extractor.sanitize(title).trim()
        suffix = suffix.replace(Regex("(?i)^chapter\\s+[0-9]+\\s*[-:]\\s*"), "")
        suffix = suffix.replace(Regex("(?i)^chapter\\s+[0-9]+$"), "")
        suffix = suffix.take(80).trimEnd('.', ' ', '-')
        if (suffix.isEmpty()) return "Chapter $n.txt"
        return "Chapter $n - $suffix.txt"
    }

    /* What a page of a book without chapters is called. */
    fun pageName(number: Int) = "Page $number"

    /* The name this app gave a piece whose text names none ("Page 12"), or
       null. The first line of such a piece is an ordinary sentence, not a
       heading. Read from the chapter's file name, so it holds for books
       added long ago too. */
    fun givenName(chapter: String): String? = GIVEN_NAME.find(chapter)?.groupValues?.get(1)

    /* A book downloaded whole from a site: the site's title, author and
       blurb are the ones its page shows, so they win wherever it has them,
       and the file's own fill the gaps. The chapters are always the file's. */
    fun withSiteData(book: Book, title: String?, author: String?, description: String?) = book.copy(
        title = title?.trim()?.ifEmpty { null } ?: book.title,
        author = author?.trim()?.ifEmpty { null } ?: book.author,
        description = description?.trim()?.ifEmpty { null } ?: book.description,
    )

    fun summary(title: String, count: Int, byPage: Boolean): String {
        val unit = when {
            count == 1 && byPage -> "page"
            byPage -> "pages"
            count == 1 -> "chapter"
            else -> "chapters"
        }
        return "Added \"$title\" — $count $unit."
    }

    fun read(name: String, bytes: ByteArray): Book {
        if (bytes.isEmpty()) throw CannotRead(EMPTY)
        if (bytes.size > MAX_BYTES) throw CannotRead(TOO_BIG)
        val format = formatOf(bytes, name) ?: throw CannotRead(CHOOSE)
        try {
            return when (format) {
                Format.PDF -> readPdf(bytes, fallbackTitle(name))
                Format.EPUB -> readEpub(bytes, fallbackTitle(name))
                Format.KINDLE -> readKindle(bytes, fallbackTitle(name))
            }
        } catch (e: CannotRead) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw CannotRead(TOO_BIG)
        } catch (e: StackOverflowError) {
            /* a broken file can nest without end */
            throw CannotRead(COULDNT)
        } catch (e: Exception) {
            throw CannotRead(COULDNT)
        }
    }

    /* What the bytes are, or failing that what the name says they are. */
    internal fun formatOf(bytes: ByteArray, name: String): Format? = sniff(bytes) ?: formatOf(name)

    private fun sniff(bytes: ByteArray): Format? = when {
        BookBytes.hasAt(bytes, 0, "%PDF-") -> Format.PDF
        KindleFile.isKindle(bytes) -> Format.KINDLE
        BookBytes.hasAt(bytes, 0, "PK") && zipLooksEpub(bytes) -> Format.EPUB
        else -> null
    }

    /* ---- EPUB ---- */

    private fun readEpub(bytes: ByteArray, fallback: String): Book {
        val epub = openEpub(bytes) ?: throw CannotRead(COULDNT)
        val toc = tocEntries(epub)
        val items = epub.items.associateBy { it.id }
        val docs = ArrayList<HtmlDoc>()
        for (ref in epub.opf.allElements.filter { isNamed(it, "itemref") }) {
            val item = items[ref.attr("idref")] ?: continue
            if (item.isNav || item.isNcx || !item.isHtml) continue
            val path = epub.pathOf(item.href)
            val body = Jsoup.parse(ByteArrayInputStream(zipFind(epub.files, path) ?: continue), null, "").body()
            dropUnread(body)
            val take: (Element) -> Fig? = { figOf(it, folderOf(path), epub.files) }
            val whole = passageOf(body, take)
            if (whole.isEmpty) continue
            val heading = firstHeading(body).ifEmpty {
                val file = path.substringAfterLast('/')
                if (whole.images.isNotEmpty() && file.contains("cover", ignoreCase = true)) "Cover" else ""
            }
            docs.add(HtmlDoc(whole, heading, body, take, toc[path.lowercase()].orEmpty()))
        }
        /* Each spine file is a chapter the book already divided. */
        val split = when {
            docs.size == 1 -> piecesFromHtml(docs[0].body, docs[0].take)
            spineIsPages(docs.map { it.whole.text }) -> pagesApart(docs.map { it.whole })
            /* With no table of contents the spine is all there is: each
               file stays a chapter, short ones too. */
            toc.isEmpty() -> Split(docs.flatMap { tocPieces(it) }.map { chapter(it.title, it.body) }, false)
            else -> Split(foldShort(joinUntitled(docs.flatMap { tocPieces(it) })), false)
        }
        if (split.chapters.isEmpty()) throw CannotRead(NO_TEXT)
        if (!readable(split.chapters.joinToString("\n") { it.text })) throw CannotRead(COULDNT)
        return Book(
            cleanTitle(epub.text("title")).ifEmpty { fallback },
            cleanAuthor(epub.texts("creator").joinToString(", ")),
            cleanDesc(epub.text("description")),
            Format.EPUB, split.chapters, split.byPage,
        )
    }

    private class HtmlDoc(
        val whole: Passage,
        val heading: String,
        val body: Element,
        val take: (Element) -> Fig?,
        val toc: List<TocEntry>,
    )

    /* An EPUB's package: what is in the book, and where. */
    internal class Epub(val files: Map<String, ByteArray>, private val opfPath: String, val opf: Document) {

        class Item(el: Element) {
            val id: String = el.attr("id")
            val href: String = el.attr("href")
            val media = el.attr("media-type").lowercase()
            private val props = el.attr("properties").lowercase().split(Regex("\\s+"))
            val isNav = "nav" in props
            val isCover = "cover-image" in props
            val isNcx = media.contains("ncx") || href.lowercase().endsWith(".ncx")
            val isHtml = media.contains("html") || media.contains("xml") || isHtmlName(href.lowercase())
        }

        val items = opf.allElements.filter { isNamed(it, "item") }.map { Item(it) }

        /* Where in the zip a file the package names is. */
        fun pathOf(href: String) = resolvePath(folderOf(opfPath), href)

        /* The book details under this name, blank ones left out. */
        fun texts(name: String): List<String> =
            opf.allElements.filter { isNamed(it, name) }.map { it.text().trim() }.filter { it.isNotEmpty() }

        fun text(name: String) = texts(name).firstOrNull().orEmpty()
    }

    /* `want` narrows what is unpacked beyond the package itself, for a
       caller that does not need the whole book. Null when this is not an
       EPUB that can be opened. */
    internal fun openEpub(bytes: ByteArray, want: (String) -> Boolean = { true }): Epub? {
        val files = readZip(bytes) { it.endsWith(".opf", ignoreCase = true) || it.endsWith(CONTAINER, ignoreCase = true) || want(it) }
        val opfPath = xml(zipFind(files, CONTAINER) ?: return null)
            .allElements.firstOrNull { isNamed(it, "rootfile") }?.attr("full-path")?.trim().orEmpty()
        return Epub(files, opfPath, xml(zipFind(files, opfPath) ?: return null))
    }

    private fun xml(bytes: ByteArray): Document =
        Jsoup.parse(ByteArrayInputStream(bytes), null, "", Parser.xmlParser())

    /* By name alone: files disagree on the prefix ("dc:title", "title"). */
    internal fun isNamed(el: Element, name: String) = el.tagName().substringAfter(':').equals(name, ignoreCase = true)

    /* One line of the book's own table of contents: the file it points
       at, the element id inside it (empty for the top of the file). */
    private class TocEntry(val fragment: String, val title: String)

    /* The table of contents, by file, in reading order. An EPUB 3 nav
       document wins over the older toc.ncx when a book carries both. */
    private fun tocEntries(epub: Epub): Map<String, List<TocEntry>> {
        fun load(item: Epub.Item?): Pair<String, Document>? {
            val path = epub.pathOf((item ?: return null).href)
            return path to xml(zipFind(epub.files, path) ?: return null)
        }
        val links = ArrayList<Pair<String, String>>()
        /* only the nav marked as the table of contents: a page list or
           landmarks would cut the book at every printed page */
        var path = ""
        load(epub.items.firstOrNull { it.isNav })?.let { (p, doc) ->
            doc.allElements.firstOrNull { isNamed(it, "nav") && it.attr("epub:type").split(' ').contains("toc") }
                ?.let { toc ->
                    path = p
                    for (a in toc.select("a[href]")) links.add(a.attr("href") to a.text().trim())
                }
        }
        if (links.isEmpty()) load(epub.items.firstOrNull { it.isNcx })?.let { (p, doc) ->
            path = p
            for (point in doc.allElements.filter { isNamed(it, "navPoint") }) {
                val src = point.children().firstOrNull { isNamed(it, "content") }?.attr("src").orEmpty()
                val label = point.children().firstOrNull { isNamed(it, "navLabel") }?.text()?.trim().orEmpty()
                if (src.isNotEmpty()) links.add(src to label)
            }
        }
        val out = LinkedHashMap<String, MutableList<TocEntry>>()
        for ((href, title) in links) {
            if (title.isEmpty()) continue
            /* by lower-case path: files are found in the zip ignoring case */
            out.getOrPut(resolvePath(folderOf(path), href).lowercase()) { ArrayList() }
                .add(TocEntry(unescaped(href.substringAfter('#', "")), title))
        }
        return out
    }

    /* A spine file cut where its table-of-contents entries point. Some
       books put several stories in one file and mark each story only with
       an id; without the cut they read as one chapter. Each piece takes
       the title of the last entry pointing at its start (the most
       specific: "A Scandal in Bohemia", not the collection above it). */
    private fun tocPieces(d: HtmlDoc): List<Piece> {
        val first = d.body.firstElementChild()
        /* a cut lands on the paragraph holding the anchor, so an anchor in
           the middle of a line never splits that line between chapters */
        fun cutAt(id: String): Element? {
            var el = d.body.getElementById(id) ?: return null
            while (el.parent() != null && el.parent() != d.body && el.normalName() !in BLOCK) el = el.parent()!!
            return el
        }
        val topEntry = d.toc.lastOrNull { it.fragment.isEmpty() || cutAt(it.fragment) == first }
        val cuts = LinkedHashMap<Element, String>()
        for (e in d.toc) {
            if (e.fragment.isEmpty()) continue
            val el = cutAt(e.fragment) ?: continue
            if (el == first) continue
            cuts[el] = e.title
        }
        var title = topEntry?.title ?: d.heading
        var listed = topEntry != null
        if (cuts.isEmpty()) return listOf(Piece(title, d.whole, listed))
        val out = ArrayList<Piece>()
        val reading = Reading(d.take)
        fun flush() {
            val p = reading.cut()
            if (!p.isEmpty) out.add(Piece(title, p, listed))
        }
        reading.read(d.body) { el ->
            cuts[el]?.let {
                flush()
                title = it
                listed = true
            }
            true
        }
        flush()
        return out
    }

    /* In a book with a table of contents, a file with no entry and no
       heading of its own carries on the chapter before it: converters
       split long chapters into files at arbitrary points. */
    private fun joinUntitled(pieces: List<Piece>): List<Piece> {
        val out = ArrayList<Piece>()
        for (p in pieces) {
            val last = out.lastOrNull()
            if (!p.listed && p.title.isEmpty() && last != null) {
                out[out.lastIndex] = Piece(last.title, joined(listOf(last.body, p.body)), last.listed)
            } else {
                out.add(p)
            }
        }
        return out
    }

    /* A spine piece, and whether the table of contents names its start. */
    private class Piece(val title: String, val body: Passage, val listed: Boolean)

    private fun chapter(title: String, p: Passage) = Chapter(title, p.text, p.images)

    private fun joined(parts: List<Passage>, between: String = "\n") = Passage(
        parts.map { it.text }.filter { it.isNotEmpty() }.joinToString(between),
        parts.flatMap { it.images },
    )

    /* A piece too short to read on its own — a title page split one line
       per file, a bare "Chapter 6" whose text is in the next file — opens
       the chapter after it instead of standing alone. That chapter keeps
       its own title; the short piece's words stay at its top. A piece the
       table of contents names folds only when it is a line or so: some
       contents list every title-page line, but a short poem is short on
       purpose and stays its own chapter. */
    private fun foldShort(pieces: List<Piece>): List<Chapter> {
        val out = ArrayList<Chapter>()
        var carry: Piece? = null
        for (p in pieces) {
            val merged = carry?.let { Piece(p.title.ifEmpty { it.title }, joined(listOf(it.body, p.body)), p.listed) } ?: p
            val scrap = letters(merged.body.text) < if (p.listed) FOLD_LISTED_LETTERS else FOLD_LETTERS
            carry = merged.takeIf { scrap }
            if (!scrap) out.add(chapter(merged.title, merged.body))
        }
        carry?.let { out.add(chapter(it.title, it.body)) }
        return out
    }

    private fun isHtmlName(name: String) =
        name.endsWith(".html") || name.endsWith(".xhtml") || name.endsWith(".htm")

    private fun spineIsPages(texts: List<String>): Boolean {
        if (texts.size < 2) return false
        if (texts.count { headingOf(it) != null } >= 2) return false
        val lengths = texts.map { it.length }.sorted()
        return lengths[lengths.size / 2] < 1500
    }

    /* ---- HTML chapters and pages ---- */

    internal class Split(val chapters: List<Chapter>, val byPage: Boolean)

    /* A stretch of a book: its text, and the pictures in it in order. */
    private class Passage(val text: String, val images: List<Fig>) {
        val isEmpty get() = letters(text) == 0 && images.isEmpty()
    }

    /* Turns HTML into passages: a block tag or a <br> starts a new line, and
       a picture tag is the picture `take` finds for it. */
    private class Reading(private val take: (Element) -> Fig?) {
        private val buf = StringBuilder()
        private val images = ArrayList<Fig>()

        /* `at` is told of each element before it is read, so it can cut
           there. Answering false leaves out what the element holds. */
        fun read(node: Node, at: (Element) -> Boolean = { true }) {
            if (node is TextNode) appendText(buf, node)
            if (node !is Element || !at(node)) return
            if (isPicture(node)) {
                take(node)?.let { images.add(it) }
                return
            }
            val name = node.normalName()
            val newLine = name == "br" || name in BLOCK
            if (newLine) newline(buf)
            /* a row of a table is one line */
            if (name == "td" || name == "th") buf.append(' ')
            for (c in node.childNodes()) read(c, at)
            if (newLine) newline(buf)
        }

        /* What was read since the last cut. */
        fun cut(): Passage {
            val p = Passage(cleanText(buf.toString()), images.toList())
            buf.clear()
            images.clear()
            return p
        }
    }

    private fun isPicture(el: Element) = el.normalName().let { it == "img" || it == "image" }

    private fun passageOf(body: Element, take: (Element) -> Fig?): Passage =
        Reading(take).apply { read(body) }.cut()

    /* What is never the book's text. A drawing's own words go, but many
       books wrap a full-page picture in one, and that picture stays. */
    private fun dropUnread(body: Element) {
        /* a Kindle book is every page of it run together, each one's title
           left in the middle */
        body.select("script, style, title").remove()
        for (svg in body.select("svg")) {
            for (picture in svg.select("image")) svg.before(picture)
            svg.remove()
        }
    }

    private fun firstHeading(body: Element) = body.selectFirst("h1, h2, h3")?.text()?.trim().orEmpty()

    private fun pagesApart(pages: List<Passage>) = Split(
        pages.mapIndexed { i, p -> chapter(headingOf(p.text) ?: pageName(i + 1), p) },
        true,
    )

    private fun piecesFromHtml(body: Element, take: (Element) -> Fig?): Split {
        splitByTag(body, "h1", take)?.let { return Split(it, false) }
        splitByTag(body, "h2", take)?.let { return Split(it, false) }
        val pages = splitPages(body, take)
        if (pages.size >= 2) return pagesApart(pages)
        val whole = passageOf(body, take)
        if (whole.isEmpty) return Split(emptyList(), false)
        return Split(listOf(chapter(firstHeading(body), whole)), false)
    }

    private fun splitByTag(body: Element, tag: String, take: (Element) -> Fig?): List<Chapter>? {
        if (body.select(tag).size < 2) return null
        val out = ArrayList<Chapter>()
        var title = ""
        val reading = Reading(take)
        fun flush() {
            val p = reading.cut()
            if (letters(p.text) >= MIN_CHAPTER || p.images.isNotEmpty()) out.add(chapter(title, p))
        }
        reading.read(body) { el ->
            if (el.normalName() == tag) {
                flush()
                title = el.text().trim()
            }
            true
        }
        flush()
        return out.takeIf { it.size >= 2 }
    }

    private fun splitPages(body: Element, take: (Element) -> Fig?): List<Passage> {
        val paras = body.select("p")
        val styled = paras.count { hasBreakStyle(it) }
        val ignoreCss = paras.isNotEmpty() && styled * 5 >= paras.size * 4
        val out = ArrayList<Passage>()
        var breaks = 0
        val reading = Reading(take)
        fun flush() {
            reading.cut().takeIf { !it.isEmpty }?.let { out.add(it) }
        }
        reading.read(body) { el ->
            if (isPicture(el) || !isPageBreak(el, ignoreCss)) return@read true
            breaks++
            flush()
            !markerOnly(el)
        }
        flush()
        return if (breaks >= 2) out else emptyList()
    }

    private fun isPageBreak(el: Element, ignoreCss: Boolean): Boolean {
        val tag = el.tagName().lowercase()
        if (tag == "pagebreak" || tag.endsWith(":pagebreak")) return true
        val role = (el.attr("epub:type") + " " + el.attr("type") + " " + el.attr("role")).lowercase()
        if (role.contains("pagebreak")) return true
        if (ignoreCss) return false
        return hasBreakStyle(el)
    }

    private fun hasBreakStyle(el: Element): Boolean {
        val style = el.attr("style").lowercase().replace(" ", "")
        return style.contains("page-break-before:always") || style.contains("break-before:page")
    }

    private fun markerOnly(el: Element): Boolean {
        val tag = el.tagName().lowercase()
        if (tag.contains("pagebreak")) return true
        if (el.select("img, image").isNotEmpty()) return false
        val text = el.text().trim()
        return text.isEmpty() || (text.length <= 6 && text.all { it.isDigit() || it.isWhitespace() })
    }

    /* A line that starts a chapter, not a sentence that happens to contain
       the word. "Chapter 1 was the worst day" is a sentence. */
    fun headingOf(page: String): String? {
        val lines = page.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(2).toList()
        if (lines.isEmpty()) return null
        val first = lines[0]
        if (!isChapterLine(first)) return null
        val second = lines.getOrNull(1)
        if (second != null && first.length <= 24 && looksLikeTitle(second) &&
            !Regex("[:\\-—–]").containsMatchIn(first)
        ) {
            return "$first: $second"
        }
        return first
    }

    private fun isChapterLine(line: String): Boolean {
        if (line.length > 80) return false
        if (line.split(Regex("\\s+")).size > 14) return false
        if (NAMED_PART.matches(line)) return true
        if (CJK_CHAPTER.matches(line)) return true
        val m = CHAPTER_LABEL.find(line) ?: return false
        return CHAPTER_REST.matches(m.groupValues[2].trim())
    }

    private fun looksLikeTitle(line: String): Boolean {
        if (line.length > 60) return false
        if (line.endsWith(".") || line.endsWith("!") || line.endsWith("?")) return false
        return line.split(Regex("\\s+")).size in 1..12
    }

    /* Pages grouped into chapters when at least two pages open a chapter.
       Otherwise each page stands alone. Pictures travel with the page they
       were on, and with the chapter that page joins. */
    private fun groupPages(pages: List<Passage>): Split {
        val heads = pages.map { headingOf(it.text) }
        if (heads.count { it != null } < 2) return pagesApart(pages)
        val chapters = ArrayList<Pair<String, MutableList<Passage>>>()
        for ((page, head) in pages.zip(heads)) {
            if (head != null || chapters.isEmpty()) chapters.add((head ?: OPENING) to ArrayList())
            chapters.last().second.add(page)
        }
        return Split(chapters.map { (title, parts) -> chapter(title, joined(parts, "\n\n")) }, false)
    }

    /* ---- PDF ---- */

    private fun readPdf(bytes: ByteArray, fallback: String): Book {
        val file = PdfFile(bytes)
        if (file.isLocked) throw CannotRead(LOCKED)
        val pages = file.pages().map { p -> Passage(p.text, p.pictures.map { Fig(it, "") }) }
            .filterNot { it.isEmpty }
        if (pages.none { letters(it.text) > 0 }) throw CannotRead(NO_TEXT)
        val split = groupPages(pages)
        if (!readable(split.chapters.joinToString("\n") { it.text })) throw CannotRead(COULDNT)
        return Book(fallback, "", "", Format.PDF, split.chapters, split.byPage)
    }

    /* ---- Kindle ---- */

    private fun readKindle(bytes: ByteArray, fallback: String): Book {
        if (!KindleFile.isKindle(bytes)) throw CannotRead(KINDLE_UNSUPPORTED)
        val file = KindleFile.open(bytes) ?: throw CannotRead(COULDNT)
        val first = file.header(0) ?: throw CannotRead(COULDNT)
        if (first.encrypted) throw CannotRead(LOCKED)
        var header = first
        var html = file.html(0, first)
        /* the file's newer copy of the book, when it reads better */
        for (at in if (first.kf8 < 0) emptyList() else listOf(first.kf8, first.kf8 + 1)) {
            val newer = file.header(at) ?: continue
            if (newer.encrypted) throw CannotRead(LOCKED)
            val text = file.html(at, newer) ?: continue
            if (letters(text) > letters(html)) {
                header = newer
                html = text
            }
            break
        }
        if (html.isNullOrBlank()) throw CannotRead(KINDLE_UNSUPPORTED)
        val body = Jsoup.parse(html).body()
        dropUnread(body)
        /* both copies share the pictures the first one names */
        val pictures = file.pictures(first)
        val split = piecesFromHtml(body) { kindleFig(it, pictures) }
        if (split.chapters.isEmpty() || letters(split.chapters.joinToString("\n") { it.text }) < 20) {
            throw CannotRead(NO_TEXT)
        }
        val title = cleanTitle(header.title).ifEmpty { fallback }
        return Book(
            title, cleanAuthor(header.author), cleanDesc(header.description),
            Format.KINDLE, split.chapters, split.byPage,
        )
    }

    /* ---- shared text ---- */

    private val BLOCK = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote",
        "tr", "section", "article", "pre", "figcaption", "center", "header",
        "footer", "aside", "address", "caption", "dt", "dd",
    )

    private fun newline(buf: StringBuilder) {
        if (buf.isNotEmpty() && !buf.endsWith("\n")) buf.append('\n')
    }

    /* A line here is a paragraph to the reader, and read aloud it ends the
       sentence. Where the file itself wraps its lines means nothing, except
       in a passage laid out by hand. */
    private fun appendText(buf: StringBuilder, node: TextNode) {
        val laidOut = (node.parent() as? Element)?.closest("pre") != null
        val t = if (laidOut) node.wholeText else node.text()
        if (t == " " && (buf.isEmpty() || buf.endsWith("\n") || buf.endsWith(" "))) return
        buf.append(t)
    }

    internal fun cleanText(s: String): String =
        s.replace(HSPACE_RUN, " ")
            .replace(SPACED_NEWLINE, "\n")
            .replace(NEWLINE_RUN, "\n\n")
            .trim()

    private fun letters(s: String?) = s?.count { it.isLetter() } ?: 0

    /* A custom font encoding comes back as symbols. Real prose is mostly
       letters; refuse the file rather than save a book of noise. */
    private fun readable(s: String): Boolean {
        val n = letters(s)
        if (n < 20) return false
        val symbols = s.count {
            !it.isLetter() && !it.isWhitespace() && !it.isDigit() &&
                it !in ".,;:!'\"?-—–()[]«»“”‘’…%&/"
        }
        return symbols * 2 < n
    }

    private fun oneLine(s: String, max: Int) = s.replace('\u0000', ' ').replace(Regex("\\s+"), " ").trim().take(max)

    private fun cleanTitle(s: String) = oneLine(s, 300)

    /* An author's name on one line, from a file or typed by the reader. */
    fun cleanAuthor(s: String) = oneLine(s, 200)

    /* Many books write their description as HTML. */
    private fun cleanDesc(s: String) = oneLine(if ('<' in s) Jsoup.parse(s).text() else s, 4000)

    /* ---- zip, paths, bytes ---- */

    private fun zipLooksEpub(bytes: ByteArray): Boolean = try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            generateSequence { zis.nextEntry }.take(30).any { e ->
                val name = e.name.replace('\\', '/').lowercase()
                name == "mimetype" || name.endsWith("container.xml") || name.endsWith(".opf")
            }
        }
    } catch (e: Exception) {
        false
    }

    internal fun readZip(bytes: ByteArray, want: (String) -> Boolean): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                if (e.isDirectory) continue
                val name = e.name.replace('\\', '/').trimStart('/')
                val lower = name.lowercase()
                val image = isImageName(lower)
                val text = isHtmlName(lower) || lower.endsWith(".opf") || lower.endsWith(".xml") || lower.endsWith(".ncx")
                if (!(image || text) || !want(name)) continue
                val data = BookBytes.readLimited(zis, if (image) BookBytes.MAX_PICTURE else MAX_TEXT_FILE)
                if (image) {
                    if (data == null || !BookBytes.isPictureAt(data, 0) || total + data.size > MAX_BYTES) continue
                } else if (data == null || total + data.size > MAX_BYTES) {
                    throw CannotRead(TOO_BIG)
                }
                total += data.size
                out[name] = data
            }
        }
        return out
    }

    internal fun isImageName(name: String): Boolean =
        name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") ||
            name.endsWith(".gif") || name.endsWith(".webp")

    /* A picture tag in a chapter file. The address is relative to that
       file, not the package. Remote pictures are left out — the book has
       to stand on its own once it is in the library. */
    private fun figOf(el: Element, base: String, files: Map<String, ByteArray>): Fig? {
        val src = el.attr("src").trim().ifEmpty {
            el.attr("xlink:href").trim().ifEmpty { el.attr("href").trim() }
        }
        if (src.isEmpty() || src.startsWith("#")) return null
        val alt = el.attr("alt").trim()
        val bytes = when {
            src.startsWith("data:image", ignoreCase = true) -> dataImage(src)
            src.startsWith("http://", ignoreCase = true) ||
                src.startsWith("https://", ignoreCase = true) -> null
            else -> zipFind(files, resolvePath(base, src))
        } ?: return null
        return figBytes(bytes, alt)
    }

    private fun dataImage(src: String): ByteArray? {
        val comma = src.indexOf(',')
        if (comma < 0) return null
        val meta = src.substring(0, comma).lowercase()
        val payload = src.substring(comma + 1)
        return try {
            if ("base64" in meta) java.util.Base64.getMimeDecoder().decode(payload)
            else java.net.URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.ISO_8859_1)
        } catch (e: Exception) {
            null
        }
    }

    private fun figBytes(bytes: ByteArray, alt: String): Fig? {
        if (bytes.size < 32 || bytes.size > BookBytes.MAX_PICTURE) return null
        if (!BookBytes.isPictureAt(bytes, 0)) return null
        return Fig(bytes, alt)
    }

    /* The picture a Kindle tag names by number, counting from 1: `recindex`
       in decimal, or a newer book's `kindle:embed:` address, whose digits
       run 0-9 then A-V. */
    private fun kindleFig(el: Element, pictures: List<ByteArray?>): Fig? {
        val number = el.attr("recindex").trim().toIntOrNull()
            ?: KINDLE_EMBED.find(el.attr("src"))?.groupValues?.get(1)?.toIntOrNull(32)
            ?: return null
        return pictures.getOrNull(number - 1)?.let { Fig(it, el.attr("alt").trim()) }
    }

    internal fun zipFind(zip: Map<String, ByteArray>, path: String): ByteArray? {
        zip[path]?.let { return it }
        val want = path.trimStart('/').lowercase()
        return zip.entries.firstOrNull { it.key.lowercase() == want }?.value
    }

    /* Percent escapes undone. A plus is itself here: it means a space only
       in a web form. */
    private fun unescaped(s: String): String = try {
        java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        s
    }

    private fun folderOf(path: String) = path.substringBeforeLast('/', "")

    /* The zip path of an address written in a file in folder `base`. */
    private fun resolvePath(base: String, href: String): String {
        val parts = ArrayList<String>()
        for (p in "$base/${unescaped(href.substringBefore('#').substringBefore('?'))}".split('/')) {
            when (p) {
                "", "." -> {}
                ".." -> parts.removeLastOrNull()
                else -> parts.add(p)
            }
        }
        return parts.joinToString("/")
    }

    private val CHAPTER_LABEL = Regex(
        "(?i)^(chapter|chương|chuong|phần|phan|hồi|hoi|part|book|volume|vol\\.?)\\s+(.+)$",
    )
    private val CHAPTER_REST = Regex(
        "(?i)^(\\d+|[ivxlcdm]{1,8})(\\.|(\\s*[:.\\-—–]\\s+\\S.{0,60}))?$",
    )
    private val NAMED_PART = Regex(
        "(?i)^(prologue|epilogue|preface|foreword|afterword|introduction|interlude|appendix)" +
            "(\\s*[:.\\-—–]\\s+\\S.{0,60})?$",
    )
    private val CJK_CHAPTER = Regex("^第\\s*[0-9０-９]+\\s*[章回].{0,40}$")

    private const val OPENING = "Opening"
    private val GIVEN_NAME = Regex("^Chapter \\d+ - (Page \\d+|$OPENING)\\.txt$")

    private val HSPACE_RUN = Regex("[\\u0000\\t\\u000B\\f\\r \\u00A0]+")
    private val SPACED_NEWLINE = Regex(" *\\n *")
    private val NEWLINE_RUN = Regex("\\n{3,}")

    private val KINDLE_EMBED = Regex("kindle:embed:([0-9A-V]+)", RegexOption.IGNORE_CASE)

    private const val CONTAINER = "META-INF/container.xml"
    private const val MAX_TEXT_FILE = 8 * 1024 * 1024
    private const val MIN_CHAPTER = 20
    /* about two lines of prose: under it, an unnamed piece is a scrap */
    private const val FOLD_LETTERS = 200
    /* a title-page line or a bare chapter number */
    private const val FOLD_LISTED_LETTERS = 60
}
