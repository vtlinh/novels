package dev.vtlinh.noveldownloader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.Inflater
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

    fun formatOf(name: String): Format? {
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
        val stem = raw.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "book" }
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

    fun uniqueName(wanted: String, taken: Set<String>): String {
        if (wanted !in taken) return wanted
        var n = 2
        while ("$wanted ($n)" in taken) n++
        return "$wanted ($n)"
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
        val sniffed = sniff(bytes)
        val hinted = formatOf(name)
        if (hinted == Format.KINDLE && sniffed == null && name.lowercase().endsWith(".kfx")) {
            throw CannotRead(KINDLE_UNSUPPORTED)
        }
        val format = sniffed ?: hinted ?: throw CannotRead(CHOOSE)
        try {
            return when (format) {
                Format.PDF -> readPdf(bytes, fallbackTitle(name))
                Format.EPUB -> readEpub(bytes, fallbackTitle(name))
                Format.KINDLE -> readKindle(bytes, fallbackTitle(name))
            }
        } catch (e: CannotRead) {
            throw e
        } catch (e: Exception) {
            throw CannotRead(COULDNT)
        }
    }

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
        for (ref in epub.opf.allElements.filter { it.named("itemref") }) {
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

        val items = opf.allElements.filter { it.named("item") }.map { Item(it) }

        /* Where in the zip a file the package names is. */
        fun pathOf(href: String) = resolvePath(folderOf(opfPath), href)

        /* The book details under this name, blank ones left out. */
        fun texts(name: String): List<String> =
            opf.allElements.filter { it.named(name) }.map { it.text().trim() }.filter { it.isNotEmpty() }

        fun text(name: String) = texts(name).firstOrNull().orEmpty()
    }

    /* `want` narrows what is unpacked beyond the package itself, for a
       caller that does not need the whole book. Null when this is not an
       EPUB that can be opened. */
    internal fun openEpub(bytes: ByteArray, want: (String) -> Boolean = { true }): Epub? {
        val files = readZip(bytes) { it.endsWith(".opf", ignoreCase = true) || it.endsWith(CONTAINER, ignoreCase = true) || want(it) }
        val opfPath = xml(zipFind(files, CONTAINER) ?: return null)
            .allElements.firstOrNull { it.named("rootfile") }?.attr("full-path")?.trim().orEmpty()
        return Epub(files, opfPath, xml(zipFind(files, opfPath) ?: return null))
    }

    private fun xml(bytes: ByteArray): Document =
        Jsoup.parse(ByteArrayInputStream(bytes), null, "", Parser.xmlParser())

    /* By name alone: files disagree on the prefix ("dc:title", "title"). */
    internal fun Element.named(name: String) = tagName().substringAfter(':').equals(name, ignoreCase = true)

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
            doc.allElements.firstOrNull { it.named("nav") && it.attr("epub:type").split(' ').contains("toc") }
                ?.let { toc ->
                    path = p
                    for (a in toc.select("a[href]")) links.add(a.attr("href") to a.text().trim())
                }
        }
        if (links.isEmpty()) load(epub.items.firstOrNull { it.isNcx })?.let { (p, doc) ->
            path = p
            for (point in doc.allElements.filter { it.named("navPoint") }) {
                val src = point.children().firstOrNull { it.named("content") }?.attr("src").orEmpty()
                val label = point.children().firstOrNull { it.named("navLabel") }?.text()?.trim().orEmpty()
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
            if (node is TextNode) appendText(buf, node.wholeText)
            if (node !is Element || !at(node)) return
            if (isPicture(node)) {
                take(node)?.let { images.add(it) }
                return
            }
            val newLine = node.normalName().let { it == "br" || it in BLOCK }
            if (newLine) newline(buf)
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
        body.select("script, style").remove()
        for (svg in body.select("svg")) {
            for (picture in svg.select("image")) svg.before(picture)
            svg.remove()
        }
    }

    private fun firstHeading(body: Element) = body.selectFirst("h1, h2, h3")?.text()?.trim().orEmpty()

    private fun pagesApart(pages: List<Passage>) = Split(
        pages.mapIndexed { i, p -> chapter(headingOf(p.text) ?: "Page ${i + 1}", p) },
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
            if (head != null || chapters.isEmpty()) chapters.add((head ?: "Opening") to ArrayList())
            chapters.last().second.add(page)
        }
        return Split(chapters.map { (title, parts) -> chapter(title, joined(parts, "\n\n")) }, false)
    }

    /* ---- PDF ---- */

    private fun readPdf(bytes: ByteArray, fallback: String): Book {
        if (indexOf(bytes, "%PDF-") < 0) throw CannotRead(COULDNT)
        val byId = pdfObjects(bytes)
        if (pdfEncrypted(bytes, byId)) throw CannotRead(LOCKED)
        val pages = pdfDocumentPages(bytes, byId).filterNot { it.isEmpty }
        if (pages.isEmpty()) throw CannotRead(NO_TEXT)
        val split = groupPages(pages)
        if (split.chapters.isEmpty()) throw CannotRead(NO_TEXT)
        if (!readable(split.chapters.joinToString("\n") { it.text })) throw CannotRead(COULDNT)
        return Book(fallback, "", "", Format.PDF, split.chapters, split.byPage)
    }

    /* Pages in reading order when the file names them, pictures included.
       A file whose pages are not objects falls back to the content streams
       alone, which still has the text and simply has no pictures. */
    private fun pdfDocumentPages(bytes: ByteArray, byId: Map<Int, PdfObj>): List<Passage> {
        val structured = pdfStructured(byId)
        if (structured.any { letters(it.text) > 0 }) return structured
        return pdfPages(bytes).map { Passage(it, emptyList()) }
    }

    private class PdfObj(val id: Int, val dict: String, val stream: ByteArray?)

    private fun pdfStructured(byId: Map<Int, PdfObj>): List<Passage> {
        val out = ArrayList<Passage>()
        for (page in orderedPages(byId)) {
            val text = pageContents(page, byId)
            val images = pageImages(page, byId)
            out.add(Passage(text, images))
        }
        return out
    }

    /* Every object in the file, by number. A PDF saved again after an edit
       keeps the old object and adds the new one at the end, so the last of
       a number is the one that counts. */
    private fun pdfObjects(bytes: ByteArray): Map<Int, PdfObj> {
        val out = LinkedHashMap<Int, PdfObj>()
        var i = 0
        while (i < bytes.size - 7) {
            val at = indexOfObj(bytes, i) ?: break
            val parsed = readObj(bytes, at) ?: break
            out[parsed.first.id] = parsed.first
            val next = parsed.second
            if (next <= i) break
            i = next
        }
        return out
    }

    private fun indexOfObj(bytes: ByteArray, from: Int): Int? {
        var i = from
        while (i < bytes.size - 6) {
            val at = indexOf(bytes, " obj", i)
            if (at < 0) return null
            val after = at + 4
            val boundary = after >= bytes.size || isDelim(bytes[after])
            if (boundary && objId(bytes, at) != null) return at
            i = at + 4
        }
        return null
    }

    private fun objId(bytes: ByteArray, objAt: Int): Int? {
        var i = objAt - 1
        if (i < 0 || !isDigitByte(bytes[i])) return null
        while (i >= 0 && isDigitByte(bytes[i])) i--
        if (i < 0 || !isWs(bytes[i])) return null
        i--
        if (i < 0 || !isDigitByte(bytes[i])) return null
        val idEnd = i + 1
        while (i >= 0 && isDigitByte(bytes[i])) i--
        if (i >= 0 && !isWs(bytes[i])) return null
        return String(bytes, i + 1, idEnd - (i + 1), ISO).toIntOrNull()
    }

    private fun isDigitByte(b: Byte): Boolean {
        val c = b.toInt() and 0xFF
        return c in '0'.code..'9'.code
    }

    private fun readObj(bytes: ByteArray, objAt: Int): Pair<PdfObj, Int>? {
        val id = objId(bytes, objAt) ?: return null
        var i = objAt + 4
        while (i < bytes.size && isWs(bytes[i])) i++
        if (i + 1 >= bytes.size || bytes[i] != '<'.code.toByte() || bytes[i + 1] != '<'.code.toByte()) {
            val end = indexOf(bytes, "endobj", i).let { if (it < 0) bytes.size else it }
            /* an array is kept: a picture's colours can be one */
            val body = if (i < end && bytes[i] == '['.code.toByte()) String(bytes, i, end - i, ISO) else ""
            return PdfObj(id, body, null) to minOf(bytes.size, end + 6)
        }
        val dictEnd = dictEndForward(bytes, i)
        if (dictEnd <= i + 2) return null
        val dict = String(bytes, i, dictEnd - i, ISO)
        var j = dictEnd
        while (j < bytes.size && isWs(bytes[j])) j++
        if (j + 6 <= bytes.size && String(bytes, j, 6, ISO) == "stream" &&
            (j + 6 >= bytes.size || isWs(bytes[j + 6]))
        ) {
            var start = j + 6
            if (start < bytes.size && bytes[start] == '\r'.code.toByte()) start++
            if (start < bytes.size && bytes[start] == '\n'.code.toByte()) start++
            val len = directLength(dict)
            if (len != null && len >= 0 && start.toLong() + len <= bytes.size) {
                val stream = bytes.copyOfRange(start, start + len)
                return PdfObj(id, dict, stream) to (start + len)
            }
            val end = indexOf(bytes, "endstream", start)
            if (end < 0) return PdfObj(id, dict, null) to bytes.size
            return PdfObj(id, dict, bytes.copyOfRange(start, end)) to (end + 9)
        }
        return PdfObj(id, dict, null) to j
    }

    private fun orderedPages(byId: Map<Int, PdfObj>): List<PdfObj> {
        val out = ArrayList<PdfObj>()
        val seen = HashSet<Int>()
        fun walk(obj: PdfObj) {
            if (!seen.add(obj.id)) return
            if (isPage(obj.dict)) {
                out.add(obj)
                return
            }
            for (id in kidsOf(obj.dict)) byId[id]?.let { walk(it) }
        }
        for (obj in byId.values) if (isPages(obj.dict)) walk(obj)
        if (out.isNotEmpty()) return out
        return byId.values.filter { isPage(it.dict) }
    }

    private fun isPage(dict: String) =
        PDF_TYPE_PAGE.containsMatchIn(dict) && !isPages(dict)

    private fun isPages(dict: String) = PDF_TYPE_PAGES.containsMatchIn(dict)

    private fun kidsOf(dict: String): List<Int> {
        val m = PDF_KIDS.find(dict) ?: return emptyList()
        return refIds(m.groupValues[1])
    }

    private fun refIds(body: String): List<Int> =
        PDF_REF.findAll(body).map { it.groupValues[1].toInt() }.toList()

    /* A page's drawing can be cut into several streams at any point, even in
       the middle of a line, so they are read as the one they stand for. */
    private fun pageContents(page: PdfObj, byId: Map<Int, PdfObj>): String {
        val m = PDF_CONTENTS.find(page.dict) ?: return ""
        val whole = ByteArrayOutputStream()
        for (id in refIds(m.groupValues[1])) {
            val obj = byId[id] ?: continue
            whole.write(decodeStream(obj.dict, obj.stream ?: continue) ?: continue)
            whole.write('\n'.code)
        }
        return pdfText(whole.toByteArray())
    }

    private fun pageImages(page: PdfObj, byId: Map<Int, PdfObj>): List<Fig> {
        /* a page may only point at its list of pictures */
        val resources = PDF_RESOURCES_REF.find(page.dict)?.let { byId[it.groupValues[1].toIntOrNull()]?.dict }
        val m = PDF_XOBJECT.find(resources ?: page.dict)
            ?: return emptyList()
        val out = ArrayList<Fig>()
        for (id in refIds(m.groupValues[1])) {
            val obj = byId[id] ?: continue
            if (!PDF_SUBTYPE_IMAGE.containsMatchIn(obj.dict)) continue
            val bytes = rasterOf(obj, byId) ?: continue
            out.add(Fig(bytes, ""))
        }
        return out
    }

    /* Every picture in the file, whichever page it is on. Unlike pageImages
       this needs no page to name them: newer PDFs pack their page list away
       where pdfObjects does not look, but a picture is always an object of
       its own. */
    internal fun pdfPictures(bytes: ByteArray): Sequence<ByteArray> {
        val byId = pdfObjects(bytes)
        val objs = byId.values
        /* what makes another picture see-through, not a picture itself */
        val masks = objs.flatMap { o -> PDF_MASK_REF.findAll(o.dict).map { it.groupValues[1].toIntOrNull() } }.toSet()
        return objs.asSequence()
            .filter { PDF_SUBTYPE_IMAGE.containsMatchIn(it.dict) && it.id !in masks }
            .mapNotNull { rasterOf(it, byId) }
            .distinctBy { it.contentHashCode() }
    }

    private fun rasterOf(obj: PdfObj, byId: Map<Int, PdfObj>): ByteArray? {
        val raw = obj.stream ?: return null
        if (raw.size > BookBytes.MAX_PICTURE) return null
        val dict = obj.dict
        if (hasFilter(dict, "DCTDecode") || hasFilter(dict, "DCT")) {
            return raw.takeIf { BookBytes.isPictureAt(it, 0) }
        }
        if (hasFilter(dict, "FlateDecode") || hasFilter(dict, "Fl")) {
            val pixels = decodeStream(dict, raw) ?: return null
            if (BookBytes.isPictureAt(pixels, 0)) return pixels
            return pngFromRaw(dict, pixels, byId)
        }
        if (!dict.contains("/Filter") && BookBytes.isPictureAt(raw, 0)) return raw
        return null
    }

    private fun hasFilter(dict: String, name: String): Boolean {
        val m = PDF_FILTER.find(dict) ?: return false
        return PDF_NAME.findAll(m.groupValues[1]).any { it.groupValues[1] == name }
    }

    /* An uncompressed gray, colour or palette image, wrapped so a phone can draw it.
       Anything else (a mask, 1-bit, a CMYK plate) is left out. */
    private fun pngFromRaw(dict: String, pixels: ByteArray, byId: Map<Int, PdfObj>): ByteArray? {
        val w = Regex("/Width\\s+(\\d+)").find(dict)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val h = Regex("/Height\\s+(\\d+)").find(dict)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (w !in 1..4000 || h !in 1..4000) return null
        val bits = Regex("/BitsPerComponent\\s+(\\d+)").find(dict)?.groupValues?.get(1)?.toIntOrNull() ?: 8
        if (bits != 8) return null
        val space = PDF_COLORSPACE_REF.find(dict)?.let { byId[it.groupValues[1].toIntOrNull()]?.dict } ?: dict
        val palette = if (space.contains("/Indexed")) paletteOf(space, byId) ?: return null else null
        val cs = when {
            palette != null -> 1
            space.contains("/DeviceGray") || space.contains("/CalGray") -> 1
            space.contains("/DeviceRGB") || space.contains("/CalRGB") -> 3
            else -> return null
        }
        val stride = w * cs
        if (pixels.size < h * stride) return null
        val raw = ByteArray(h * (stride + 1))
        var o = 0
        var p = 0
        for (y in 0 until h) {
            raw[o++] = 0
            pixels.copyInto(raw, o, p, p + stride)
            o += stride
            p += stride
        }
        val zipped = deflateBytes(raw) ?: return null
        return pngWrap(w, h, cs, palette, zipped)
    }

    /* The colours of an /Indexed picture, when they are red, green and blue
       in a stream of their own. */
    private fun paletteOf(space: String, byId: Map<Int, PdfObj>): ByteArray? {
        val m = PDF_INDEXED.find(space) ?: return null
        val size = ((m.groupValues[1].toIntOrNull() ?: return null) + 1) * 3
        val table = byId[m.groupValues[2].toIntOrNull()] ?: return null
        val colours = decodeStream(table.dict, table.stream ?: return null) ?: return null
        return colours.takeIf { size in 3..768 && it.size == size }
    }

    private fun deflateBytes(data: ByteArray): ByteArray? {
        val def = java.util.zip.Deflater()
        return try {
            def.setInput(data)
            def.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n == 0) break
                out.write(buf, 0, n)
            }
            if (!def.finished()) null else out.toByteArray()
        } finally {
            def.end()
        }
    }

    private fun pngWrap(w: Int, h: Int, cs: Int, palette: ByteArray?, idat: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArray(13)
        writeInt(ihdr, 0, w)
        writeInt(ihdr, 4, h)
        ihdr[8] = 8
        ihdr[9] = when {
            palette != null -> 3
            cs == 1 -> 0
            else -> 2
        }
        pngChunk(out, "IHDR", ihdr)
        if (palette != null) pngChunk(out, "PLTE", palette)
        pngChunk(out, "IDAT", idat)
        pngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun pngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val len = ByteArray(4)
        writeInt(len, 0, data.size)
        out.write(len)
        val tb = type.toByteArray(Charsets.US_ASCII)
        out.write(tb)
        out.write(data)
        val crc = java.util.zip.CRC32()
        crc.update(tb)
        crc.update(data)
        val c = ByteArray(4)
        writeInt(c, 0, crc.value.toInt())
        out.write(c)
    }

    private fun writeInt(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte()
        b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte()
        b[o + 3] = v.toByte()
    }

    /* Content streams, in the order they sit in the file. A page's text is
       almost always its own stream, and that stream is almost never packed
       into an object stream, so this still finds the pages when the cross
       reference is itself a stream. */
    private fun pdfPages(bytes: ByteArray): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < bytes.size - 8) {
            val at = indexOf(bytes, "stream", i)
            if (at < 0) break
            if (at > 0 && !isWs(bytes[at - 1])) {
                i = at + 6
                continue
            }
            val dict = dictBefore(bytes, at)
            if (dict == null || skipStream(dict)) {
                i = at + 6
                continue
            }
            val len = directLength(dict)
            var start = at + 6
            if (start < bytes.size && bytes[start] == '\r'.code.toByte()) start++
            if (start < bytes.size && bytes[start] == '\n'.code.toByte()) start++
            if (len == null || len < 0 || start.toLong() + len > bytes.size) {
                i = at + 6
                continue
            }
            val raw = bytes.copyOfRange(start, start + len)
            val decoded = decodeStream(dict, raw)
            if (decoded != null && (indexOf(decoded, "Tj") >= 0 || indexOf(decoded, "TJ") >= 0)) {
                val text = pdfText(decoded)
                if (letters(text) > 0) out.add(text)
            }
            i = start + len
        }
        return out
    }

    /* A locked file says so in its trailer, or in newer files in the
       dictionary of the stream that took the trailer's place. */
    private fun pdfEncrypted(bytes: ByteArray, byId: Map<Int, PdfObj>): Boolean {
        val start = lastIndexOf(bytes, "trailer")
        if (start >= 0) {
            val end = minOf(bytes.size, start + 2000)
            if (String(bytes, start, end - start, ISO).contains("/Encrypt")) return true
        }
        return byId.values.any { PDF_TYPE_XREF.containsMatchIn(it.dict) && it.dict.contains("/Encrypt") }
    }

    private fun skipStream(dict: String): Boolean {
        if (dict.contains("/ObjStm")) return true
        if (dict.contains("/XRef")) return true
        if (dict.contains("/Image")) return true
        if (dict.contains("/Metadata")) return true
        return false
    }

    private fun directLength(dict: String): Int? {
        val m = PDF_LENGTH.find(dict) ?: return null
        val after = dict.substring(m.range.last + 1).trimStart()
        if (PDF_LEADING_REF.containsMatchIn(after)) return null
        return m.groupValues[1].toIntOrNull()
    }

    /* The dictionary that ends immediately before `stream`. Nested
       dictionaries count, so a /DecodeParms inside it is not mistaken for
       the dictionary itself. */
    private fun dictBefore(bytes: ByteArray, streamAt: Int): String? {
        var i = streamAt - 1
        while (i >= 0 && isWs(bytes[i])) i--
        if (i < 1 || bytes[i] != '>'.code.toByte() || bytes[i - 1] != '>'.code.toByte()) return null
        val end = i + 1
        var depth = 0
        var j = i
        val stop = maxOf(0, streamAt - 8000)
        while (j >= stop + 1) {
            if (bytes[j] == '>'.code.toByte() && bytes[j - 1] == '>'.code.toByte()) {
                depth++
                j -= 2
                continue
            }
            if (bytes[j] == '<'.code.toByte() && bytes[j - 1] == '<'.code.toByte()) {
                depth--
                if (depth == 0) return String(bytes, j - 1, end - (j - 1), ISO)
                j -= 2
                continue
            }
            j--
        }
        return null
    }

    private fun decodeStream(dict: String, raw: ByteArray): ByteArray? {
        if (PDF_PREDICTOR.containsMatchIn(dict)) return null
        val filter = PDF_FILTER.find(dict)?.groupValues?.get(1)
        val names = if (filter == null) emptyList()
        else PDF_NAME.findAll(filter).map { it.groupValues[1] }.toList()
        var data = raw
        for (f in names) {
            data = when (f) {
                "FlateDecode", "Fl" -> inflate(data) ?: return null
                "ASCIIHexDecode", "AHx" -> asciiHex(data)
                "ASCII85Decode", "A85" -> ascii85(data)
                else -> return null
            }
        }
        return data
    }

    private fun inflate(data: ByteArray): ByteArray? {
        fun run(nowrap: Boolean): ByteArray? {
            val inf = Inflater(nowrap)
            inf.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            return try {
                while (!inf.finished()) {
                    val n = inf.inflate(buf)
                    if (n == 0) {
                        if (inf.needsInput() || inf.needsDictionary()) break
                    } else {
                        if (out.size() + n > 8_000_000) return null
                        out.write(buf, 0, n)
                    }
                }
                if (out.size() == 0) null else out.toByteArray()
            } catch (e: Exception) {
                if (out.size() == 0) null else out.toByteArray()
            } finally {
                inf.end()
            }
        }
        return run(false) ?: run(true)
    }

    private fun asciiHex(data: ByteArray): ByteArray {
        val hex = String(data, ISO).filter { it in HEX_DIGITS }
        val even = if (hex.length % 2 == 0) hex else hex + "0"
        return ByteArray(even.length / 2) { even.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /* Five printable characters for every four bytes, "z" for four zeros,
       and "~>" at the end. A short last group is padded with the highest
       digit and gives one byte fewer than it has characters. */
    private fun ascii85(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val group = IntArray(5)
        var n = 0
        fun flush() {
            if (n < 2) return
            for (k in n until 5) group[k] = 84
            val value = group.fold(0L) { sum, digit -> sum * 85 + digit }
            for (k in 0 until n - 1) out.write((value shr (24 - 8 * k)).toInt() and 0xFF)
            n = 0
        }
        for (b in data) {
            val c = b.toInt() and 0xFF
            if (c == '~'.code) break
            if (c == 'z'.code && n == 0) out.write(ByteArray(4))
            if (c !in '!'.code..'u'.code) continue
            group[n++] = c - '!'.code
            if (n == 5) flush()
        }
        flush()
        return out.toByteArray()
    }

    private fun pdfText(data: ByteArray): String {
        val sb = StringBuilder()
        val stack = ArrayList<Any>()
        var i = 0
        var lastY: Double? = null
        var fontSize = 1.0
        val overprint = Overprint(sb)
        fun newline() {
            if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
        }
        fun space() {
            if (sb.isNotEmpty() && !sb.endsWith(" ") && !sb.endsWith("\n")) sb.append(' ')
        }
        fun apply(op: String) {
            if (op in PDF_NEW_LINE_OPS) overprint.moved(newLine = true)
            when (op) {
                "Tf" -> fontSize = kotlin.math.abs(stack.filterIsInstance<Double>().lastOrNull() ?: 1.0)
                "Tj" -> stack.filterIsInstance<String>().lastOrNull()?.let { sb.append(it) }
                "'" -> {
                    newline()
                    stack.filterIsInstance<String>().lastOrNull()?.let { sb.append(it) }
                }
                "\"" -> {
                    newline()
                    stack.filterIsInstance<String>().lastOrNull()?.let { sb.append(it) }
                }
                "TJ" -> {
                    val arr = stack.lastOrNull { it is List<*> } as? List<*>
                    if (arr != null) {
                        for (item in arr) {
                            when (item) {
                                is String -> sb.append(item)
                                is Double -> if (item <= -200.0) space()
                            }
                        }
                    }
                }
                "T*" -> newline()
                "Td", "TD" -> {
                    val nums = stack.filterIsInstance<Double>()
                    if (nums.size >= 2) {
                        val tx = nums[nums.size - 2]
                        val ty = nums[nums.size - 1]
                        val still = OVERPRINT_SHIFT * fontSize
                        val sameLine = kotlin.math.abs(ty) <= still
                        if (sameLine && (tx != 0.0 || ty != 0.0) && kotlin.math.abs(tx) <= still) {
                            overprint.again()
                        } else {
                            overprint.moved(newLine = !sameLine)
                            val before = sb.length
                            if (!sameLine) newline() else if (kotlin.math.abs(tx) >= 12.0) space()
                            overprint.start(afterGap = sb.length > before)
                        }
                    }
                }
                "Tm" -> {
                    val nums = stack.filterIsInstance<Double>()
                    if (nums.size >= 6) {
                        val y = nums.last()
                        if (lastY != null && kotlin.math.abs(y - lastY!!) > 2.0) newline()
                        lastY = y
                    }
                }
                "BT" -> lastY = null
            }
            if (op in PDF_NEW_LINE_OPS) overprint.start()
            stack.clear()
        }
        while (i < data.size) {
            while (i < data.size && isWs(data[i])) i++
            if (i >= data.size) break
            val c = data[i].toInt() and 0xFF
            when {
                c == '('.code -> {
                    val (s, n) = readLiteral(data, i)
                    stack.add(s)
                    i = n
                }
                c == '<'.code && i + 1 < data.size && data[i + 1] == '<'.code.toByte() -> {
                    val end = dictEndForward(data, i)
                    i = if (end > i) end else i + 2
                }
                c == '<'.code -> {
                    val (s, n) = readHexString(data, i)
                    if (s != null) stack.add(s)
                    i = n
                }
                c == '['.code -> {
                    val (arr, n) = readArray(data, i)
                    stack.add(arr)
                    i = n
                }
                c == '%'.code -> {
                    while (i < data.size && data[i] != '\n'.code.toByte() && data[i] != '\r'.code.toByte()) i++
                }
                c == '/'.code -> {
                    i++
                    while (i < data.size && !isDelim(data[i])) i++
                }
                isNumStart(data, i) -> {
                    val (num, n) = readNumber(data, i)
                    stack.add(num)
                    i = if (n > i) n else i + 1
                }
                c == '\''.code || c == '"'.code -> {
                    apply(c.toChar().toString())
                    i++
                }
                else -> {
                    val (op, n) = readOp(data, i)
                    if (n == i) {
                        i++
                    } else {
                        apply(op)
                        i = n
                    }
                }
            }
        }
        overprint.moved(newLine = true)
        return cleanText(sb.toString())
    }

    /* Shadowed and outlined lettering is the same words printed several
       times, each a hair's breadth from the last, and read as they come they
       repeat: "Converted to Converted to Converted to". Only the fullest
       print is kept. The prints do not all stop at the same letter, so what
       the kept one has past the shortest is what the next piece of the line
       starts with, and is taken off there. */
    private class Overprint(private val sb: StringBuilder) {
        private var pieceAt = 0
        /* where the newest print starts; the kept one is before it */
        private var printAt = 0
        private var shortest: String? = null
        private var overhang = ""
        private var carried = ""

        /* A piece of text starts where the buffer now ends. After a word gap
           it is a word of its own, whatever it starts with. */
        fun start(afterGap: Boolean = false) {
            pieceAt = sb.length
            if (afterGap) carried = ""
        }

        /* the same spot is about to be printed over */
        fun again() {
            settle()
            val text = sb.substring(minOf(pieceAt, sb.length))
            if (text.isBlank()) return
            if (shortest == null) shortest = text
            printAt = sb.length
        }

        /* the next text goes somewhere else */
        fun moved(newLine: Boolean) {
            settle()
            if (carried.isNotEmpty() && sb.startsWith(carried, pieceAt)) {
                sb.delete(pieceAt, pieceAt + carried.length)
            }
            carried = if (newLine) "" else overhang
            overhang = ""
            shortest = null
        }

        private fun settle() {
            val short = shortest ?: return
            val kept = sb.substring(pieceAt, printAt)
            val now = sb.substring(printAt)
            if (now.isEmpty()) return
            if (!samePrint(kept, now)) {
                /* other words: both stay, and nothing later reaches back past them */
                pieceAt = printAt
                shortest = null
                overhang = ""
                return
            }
            val laterStays = markOf(now).length >= markOf(kept).length
            if (laterStays) sb.delete(pieceAt, printAt) else sb.setLength(printAt)
            printAt = sb.length
            val least = if (markOf(now).length < markOf(short).length) now else short
            shortest = least
            val fullest = if (laterStays) now else kept
            overhang = fullest.substring(fullest.commonPrefixWith(least).length)
        }

        /* One print can run on past the other, but only past its end. A
           single mark can also be doubled within a print ("--" for a "-"). */
        private fun samePrint(a: String, b: String): Boolean {
            val x = markOf(a)
            val y = markOf(b)
            return x.isNotEmpty() && y.isNotEmpty() && (x.startsWith(y) || y.startsWith(x))
        }

        private fun markOf(s: String) = s.trim().let { t -> if (t.all { it == t[0] }) t.take(1) else t }
    }

    private fun readLiteral(data: ByteArray, start: Int): Pair<String, Int> {
        val raw = ByteArrayOutputStream()
        var i = start + 1
        var depth = 1
        while (i < data.size && depth > 0) {
            val c = data[i].toInt() and 0xFF
            if (c == '\\'.code && i + 1 < data.size) {
                val n = data[i + 1].toInt() and 0xFF
                when (n) {
                    'n'.code -> raw.write('\n'.code)
                    'r'.code -> raw.write('\r'.code)
                    't'.code -> raw.write('\t'.code)
                    'b'.code -> raw.write(8)
                    'f'.code -> raw.write(12)
                    '('.code, ')'.code, '\\'.code -> raw.write(n)
                    '\n'.code -> {}
                    '\r'.code -> if (i + 2 < data.size && data[i + 2] == '\n'.code.toByte()) i++
                    else -> if (n in '0'.code..'7'.code) {
                        var oct = n - '0'.code
                        var k = 1
                        while (k < 3 && i + 1 + k < data.size) {
                            val d = data[i + 1 + k].toInt() and 0xFF
                            if (d !in '0'.code..'7'.code) break
                            oct = (oct shl 3) or (d - '0'.code)
                            k++
                        }
                        raw.write(oct and 0xFF)
                        i += 1 + k
                        continue
                    } else {
                        raw.write(n)
                    }
                }
                i += 2
                continue
            }
            when (c) {
                '('.code -> {
                    depth++
                    raw.write(c)
                    i++
                }
                ')'.code -> {
                    depth--
                    if (depth == 0) {
                        i++
                        break
                    }
                    raw.write(c)
                    i++
                }
                else -> {
                    raw.write(c)
                    i++
                }
            }
        }
        return decodePdfBytes(raw.toByteArray()) to i
    }

    private fun readHexString(data: ByteArray, start: Int): Pair<String?, Int> {
        var i = start + 1
        val hex = StringBuilder()
        while (i < data.size) {
            val c = data[i].toInt().toChar()
            if (c == '>') {
                i++
                break
            }
            if (!c.isWhitespace()) hex.append(c)
            i++
        }
        val s = hex.toString()
        if (s.any { it !in HEX_DIGITS }) return null to i
        val even = if (s.length % 2 == 0) s else s + "0"
        val raw = ByteArray(even.length / 2)
        for (k in raw.indices) raw[k] = even.substring(k * 2, k * 2 + 2).toInt(16).toByte()
        return decodePdfBytes(raw) to i
    }

    private fun readArray(data: ByteArray, start: Int): Pair<List<Any>, Int> {
        val out = ArrayList<Any>()
        var i = start + 1
        while (i < data.size) {
            while (i < data.size && isWs(data[i])) i++
            if (i >= data.size) break
            val c = data[i].toInt() and 0xFF
            when {
                c == ']'.code -> return out to (i + 1)
                c == '('.code -> {
                    val (s, n) = readLiteral(data, i)
                    out.add(s)
                    i = n
                }
                c == '<'.code -> {
                    val (s, n) = readHexString(data, i)
                    if (s != null) out.add(s)
                    i = n
                }
                isNumStart(data, i) -> {
                    val (num, n) = readNumber(data, i)
                    out.add(num)
                    i = if (n > i) n else i + 1
                }
                else -> i++
            }
        }
        return out to i
    }

    private fun decodePdfBytes(raw: ByteArray): String {
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
        }
        return String(raw, WIN)
    }

    private fun readNumber(data: ByteArray, start: Int): Pair<Double, Int> {
        var i = start
        val sb = StringBuilder()
        val c0 = data[i].toInt() and 0xFF
        if (c0 == '+'.code || c0 == '-'.code) {
            sb.append(c0.toChar())
            i++
        }
        var saw = false
        while (i < data.size) {
            val c = data[i].toInt() and 0xFF
            if (c in '0'.code..'9'.code || c == '.'.code) {
                sb.append(c.toChar())
                saw = true
                i++
            } else break
        }
        if (!saw) return 0.0 to start
        return (sb.toString().toDoubleOrNull() ?: 0.0) to i
    }

    private fun readOp(data: ByteArray, start: Int): Pair<String, Int> {
        var i = start
        val sb = StringBuilder()
        while (i < data.size) {
            val c = data[i].toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c == '*'.code) {
                sb.append(c.toChar())
                i++
            } else break
        }
        return sb.toString() to i
    }

    private fun dictEndForward(data: ByteArray, start: Int): Int {
        var i = start + 2
        var depth = 1
        while (i + 1 < data.size && depth > 0) {
            if (data[i] == '<'.code.toByte() && data[i + 1] == '<'.code.toByte()) {
                depth++
                i += 2
                continue
            }
            if (data[i] == '>'.code.toByte() && data[i + 1] == '>'.code.toByte()) {
                depth--
                i += 2
                continue
            }
            i++
        }
        return i
    }

    private fun isNumStart(data: ByteArray, i: Int): Boolean {
        val c = data[i].toInt() and 0xFF
        if (c in '0'.code..'9'.code) return true
        if (c == '.'.code && i + 1 < data.size) {
            val n = data[i + 1].toInt() and 0xFF
            return n in '0'.code..'9'.code
        }
        if (c == '+'.code || c == '-'.code) {
            if (i + 1 >= data.size) return false
            val n = data[i + 1].toInt() and 0xFF
            return n in '0'.code..'9'.code || n == '.'.code
        }
        return false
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
        "tr", "section", "article", "pre", "figcaption",
    )

    private fun newline(buf: StringBuilder) {
        if (buf.isNotEmpty() && !buf.endsWith("\n")) buf.append('\n')
    }

    private fun appendText(buf: StringBuilder, raw: String) {
        val t = raw.replace('\u00A0', ' ').replace(TAB_CR_FF_RUN, " ")
        if (t.isEmpty()) return
        if (t.isBlank()) {
            if (buf.isNotEmpty() && !buf.endsWith("\n") && !buf.endsWith(" ")) buf.append(' ')
            return
        }
        buf.append(t.replace(SPACE_RUN, " "))
    }

    private fun cleanText(s: String): String =
        s.replace('\u0000', ' ')
            .replace(HSPACE_RUN, " ")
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

    private fun isWs(b: Byte) : Boolean {
        val c = b.toInt() and 0xFF
        return c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code || c == 0
    }

    private fun isDelim(b: Byte): Boolean {
        val c = b.toInt() and 0xFF
        return isWs(b) || c == '/'.code || c == '['.code || c == ']'.code ||
            c == '('.code || c == ')'.code || c == '<'.code || c == '>'.code ||
            c == '%'.code || c == '{'.code || c == '}'.code
    }

    private fun indexOf(data: ByteArray, needle: String, from: Int = 0): Int {
        val n = needle.toByteArray(ISO)
        if (n.isEmpty() || from > data.size - n.size) return -1
        var i = from
        while (i <= data.size - n.size) {
            var ok = true
            for (k in n.indices) {
                if (data[i + k] != n[k]) {
                    ok = false
                    break
                }
            }
            if (ok) return i
            i++
        }
        return -1
    }

    private fun lastIndexOf(data: ByteArray, needle: String): Int {
        val n = needle.toByteArray(ISO)
        if (n.isEmpty() || n.size > data.size) return -1
        var i = data.size - n.size
        while (i >= 0) {
            var ok = true
            for (k in n.indices) {
                if (data[i + k] != n[k]) {
                    ok = false
                    break
                }
            }
            if (ok) return i
            i--
        }
        return -1
    }

    private val ISO: Charset = Charsets.ISO_8859_1
    private val WIN: Charset = Charset.forName("windows-1252")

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

    /* How far apart two prints of one word can be, as a share of the letter
       size. The narrowest letter is several times wider. */
    private const val OVERPRINT_SHIFT = 0.05
    private val PDF_NEW_LINE_OPS = setOf("'", "\"", "T*", "Tm", "BT")

    private val PDF_TYPE_PAGE = Regex("/Type\\s*/Page\\b")
    private val PDF_TYPE_XREF = Regex("/Type\\s*/XRef\\b")
    private val PDF_TYPE_PAGES = Regex("/Type\\s*/Pages\\b")
    private val PDF_KIDS = Regex("/Kids\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL)
    private val PDF_REF = Regex("(\\d+)\\s+\\d+\\s+R")
    private val PDF_CONTENTS = Regex("/Contents\\s*(\\[.*?]|\\d+\\s+\\d+\\s+R)", RegexOption.DOT_MATCHES_ALL)
    private val PDF_XOBJECT = Regex("/XObject\\s*<<(.*?)>>", RegexOption.DOT_MATCHES_ALL)
    private val PDF_RESOURCES_REF = Regex("/Resources\\s+(\\d+)\\s+\\d+\\s+R")
    private val PDF_COLORSPACE_REF = Regex("/ColorSpace\\s+(\\d+)\\s+\\d+\\s+R")
    /* [/Indexed base last-index colours], the colours in a stream */
    private val PDF_INDEXED = Regex("/Indexed\\b.*?\\s(\\d+)\\s+(\\d+)\\s+\\d+\\s+R\\s*]", RegexOption.DOT_MATCHES_ALL)
    private val PDF_MASK_REF = Regex("/S?Mask\\s+(\\d+)\\s+\\d+\\s+R")
    private val PDF_SUBTYPE_IMAGE = Regex("/Subtype\\s*/Image\\b")
    private val PDF_FILTER = Regex("/Filter\\s*(\\[.*?]|/\\w+)")
    private val PDF_NAME = Regex("/([A-Za-z0-9]+)")
    private val PDF_LENGTH = Regex("/Length\\s+(\\d+)\\b")
    private val PDF_LEADING_REF = Regex("^\\d+\\s+R")
    private val PDF_PREDICTOR = Regex("/Predictor\\s+([2-9]|\\d{2,})")

    private val TAB_CR_FF_RUN = Regex("[\\t\\r\\f]+")
    private val SPACE_RUN = Regex(" {2,}")
    private val HSPACE_RUN = Regex("[\\t\\u000B\\f\\r ]+")
    private val SPACED_NEWLINE = Regex(" *\\n *")
    private val NEWLINE_RUN = Regex("\\n{3,}")

    private val KINDLE_EMBED = Regex("kindle:embed:([0-9A-V]+)", RegexOption.IGNORE_CASE)

    private const val CONTAINER = "META-INF/container.xml"
    private const val MAX_TEXT_FILE = 8 * 1024 * 1024
    private const val HEX_DIGITS = "0123456789abcdefABCDEF"
    private const val MIN_CHAPTER = 20
    /* about two lines of prose: under it, an unnamed piece is a scrap */
    private const val FOLD_LETTERS = 200
    /* a title-page line or a bare chapter number */
    private const val FOLD_LISTED_LETTERS = 60
}
