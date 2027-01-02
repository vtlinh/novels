package dev.vtlinh.noveldownloader

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/* A file from the picker, split the way the reader will store it.
   Pictures stay on the chapter they were in, and one chapter can have
   more than one. Built from the shapes a real EPUB and a real PDF use —
   a cover, a shared logo, a short part page, two pictures in one chapter —
   not from a page of this app's own HTML. */
class ImportedBookTest {

    @Test
    fun `an epub keeps each picture on the chapter that showed it`() {
        val cover = png(80)
        val logo = jpeg(40)
        val door = jpeg(50)
        val key = jpeg(60)
        val book = ImportedBook.read(
            "trilogy.epub",
            epub(
                listOf(
                    "cover.html" to html(
                        "<img src=\"images/cover.png\" alt=\"\">",
                    ),
                    "title.html" to html(
                        "<p>The Trilogy</p><img src=\"images/logo.jpg\" alt=\"publisher logo\">",
                    ),
                    "part.html" to html("<h1>PART I</h1>"),
                    "c1.html" to html(
                        "<h1>1</h1><p>$PROSE</p>" +
                            "<img src=\"images/door.jpg\" alt=\"A door\">" +
                            "<img src=\"images/key.jpg\" alt=\"A key\">",
                    ),
                    "c2.html" to html("<h1>2</h1><p>$PROSE</p>"),
                    "c3.html" to html("<h1>3</h1><p>$PROSE</p>"),
                ),
                mapOf(
                    "images/cover.png" to cover,
                    "images/logo.jpg" to logo,
                    "images/door.jpg" to door,
                    "images/key.jpg" to key,
                ),
            ),
        )
        assertEquals("The Trilogy", book.title)
        assertEquals("Ada Lovelace", book.author)
        assertFalse(book.byPage)
        assertEquals(6, book.chapters.size)
        assertEquals("Cover", book.chapters[0].title)
        assertEquals(listOf(cover.size), book.chapters[0].images.map { it.bytes.size })
        assertEquals(listOf("publisher logo"), book.chapters[1].images.map { it.alt })
        assertEquals(logo.size, book.chapters[1].images[0].bytes.size)
        assertEquals("PART I", book.chapters[2].title)
        assertTrue(book.chapters[2].images.isEmpty())
        assertEquals(listOf("A door", "A key"), book.chapters[3].images.map { it.alt })
        assertEquals(listOf(door.size, key.size), book.chapters[3].images.map { it.bytes.size })
        assertTrue(book.chapters[4].images.isEmpty())
        assertTrue(ChapterName.isStored(ImportedBook.chapterFileName(0, book.chapters[0].title)))
        assertTrue(ChapterName.isStored(ImportedBook.chapterFileName(3, book.chapters[3].title)))
    }

    /* The shape of a collection converted from print: the title page split
       one line per file, a file holding three stories marked only by the
       table of contents, and a "Chapter 6" file whose text is in the next. */
    @Test
    fun `an epub follows its table of contents and folds one-line files into the next chapter`() {
        val docs = listOf(
            "s0.html" to html("<h2>The Complete Sherlock Holmes</h2>"),
            "s1.html" to html("<h2>and</h2>"),
            "s2.html" to html("<h2>BY</h2>"),
            "s3.html" to html(
                "<h2>The Adventures</h2><p>A Scandal in Bohemia</p><p>$PROSE</p>" +
                    "<p id=\"page_212\">The Red-headed League</p><p>$PROSE</p>" +
                    "<p><span id=\"page_231\"></span>A Case of Identity</p><p>$PROSE</p>",
            ),
            "s3b.html" to html("<p>Holmes laughed.</p><p>$PROSE</p>"),
            "s4.html" to html("<h2>Chapter 6</h2>"),
            "s5.html" to html("<h2>Sherlock Holmes Gives a Demonstration</h2><p>$PROSE</p>"),
            "s6.html" to html("<h2>Chapter 7</h2><p>$PROSE</p>"),
            "s7.html" to html("<h2>Chapter 8</h2><p>$PROSE</p>"),
            "s8.html" to html("<h2>Envoi</h2><p>Go, little book, and wish to all flowers in the garden, meat in the hall.</p>"),
        )
        val ncx = """
            <ncx><navMap>
            <navPoint><navLabel><text>The Complete Sherlock Holmes</text></navLabel><content src="s0.html"/></navPoint>
            <navPoint><navLabel><text>The Adventures</text></navLabel><content src="s3.html"/>
              <navPoint><navLabel><text>A Scandal in Bohemia</text></navLabel><content src="s3.html"/></navPoint>
              <navPoint><navLabel><text>The Red-headed League</text></navLabel><content src="S3.html#page%5F212"/></navPoint>
              <navPoint><navLabel><text>A Case of Identity</text></navLabel><content src="s3.html#page_231"/></navPoint>
            </navPoint>
            <navPoint><navLabel><text>Envoi</text></navLabel><content src="s8.html"/></navPoint>
            </navMap></ncx>
        """.trimIndent()
        val book = ImportedBook.read("holmes.epub", epub(docs, emptyMap(), ncx))
        assertEquals(
            listOf(
                "A Scandal in Bohemia", "The Red-headed League", "A Case of Identity",
                "Sherlock Holmes Gives a Demonstration", "Chapter 7", "Chapter 8", "Envoi",
            ),
            book.chapters.map { it.title },
        )
        /* the one-line files, named in the contents or not, open the next chapter */
        assertTrue(book.chapters[0].text.startsWith("The Complete Sherlock Holmes\nand\nBY\nThe Adventures"))
        assertFalse(book.chapters[0].text.contains("Red-headed"))
        /* a short poem the contents name stays its own chapter */
        assertEquals("Envoi", book.chapters.last().title)
        /* the entry's path differs in case and spells its id encoded */
        assertTrue(book.chapters[1].text.startsWith("The Red-headed League\nRain"))
        /* an anchor inside a line cuts before the line, not through it */
        assertTrue(book.chapters[2].text.startsWith("A Case of Identity\nRain"))
        /* a file with no heading and no entry goes on with the story before it */
        assertTrue(book.chapters[2].text.contains("Holmes laughed."))
        assertTrue(book.chapters[3].text.startsWith("Chapter 6\nSherlock Holmes Gives"))
    }

    /* Illustrated novels often wrap a full-page picture in a drawing, and a
       file name may hold a plus sign, which is a plus and not a space. */
    @Test
    fun `a wrapped picture and a file named with a plus are found`() {
        val door = jpeg(50)
        val book = ImportedBook.read(
            "x.epub",
            epub(
                listOf(
                    "c1.html" to html(
                        "<h1>1</h1><p>$PROSE</p><svg xmlns:xlink=\"http://www.w3.org/1999/xlink\">" +
                            "<title>Plate</title><image xlink:href=\"images/a+b.jpg\"/></svg>",
                    ),
                    "c+2.html" to html("<h1>2</h1><p>$PROSE</p>"),
                ),
                mapOf("images/a+b.jpg" to door),
            ),
        )
        assertEquals(listOf("1", "2"), book.chapters.map { it.title })
        assertTrue(book.chapters[0].images.single().bytes.contentEquals(door))
        assertFalse(book.chapters[0].text.contains("Plate"))
    }

    @Test
    fun `an epub description written as html is read as text`() {
        val described = epub(
            listOf("c1.html" to html("<h1>1</h1><p>$PROSE</p>")), emptyMap(),
            details = "<dc:description>&lt;p&gt;Rain &amp;amp; wind.&lt;/p&gt;&lt;p&gt;And more.&lt;/p&gt;</dc:description>",
        )
        assertEquals("Rain & wind. And more.", ImportedBook.read("x.epub", described).description)
    }

    /* A picture alone on its page still belongs to the book. */
    @Test
    fun `a page that holds only a picture is kept`() {
        val page = "<div style=\"page-break-before: always\">"
        val text = "<p>$PROSE</p>$page<img recindex=\"1\"></div>$page<p>$PROSE</p></div>"
        val book = ImportedBook.read("x.mobi", kindle(listOf(text.toByteArray()), listOf(jpeg(50))))
        assertEquals(listOf(0, 1, 0), book.chapters.map { it.images.size })
    }

    /* One story printed by the two programs most PDFs on a phone come from.
       Both number each font's letters their own way, and start a new piece
       at every change of font. */
    @Test
    fun `a pdf made by Chrome or LibreOffice reads as written`() {
        for (name in listOf("chrome.pdf", "libreoffice.pdf")) {
            val book = ImportedBook.read(name, madeBook(name))
            assertEquals(name, listOf("Chapter 1", "Chapter 2"), book.chapters.map { it.title })
            assertEquals(
                name,
                listOf(
                    "Chapter 1",
                    "Rain hit the roof and the road, and nobody in the house said a word about it. “Mưa rơi trên mái nhà,” " +
                        "she said at last, and the windows went on rattling as they had all afternoon.",
                    "He waited while the rain went on and the lamp burned low, and then AVATAR the wind Took the gate and " +
                        "threw it wide open to Yesterday.",
                    "Keep to the road, and when the river comes up over the stones you wait there until someone calls " +
                        "across to you from the other bank.",
                    "He did not answer. The second paragraph is short.",
                    "Strength 10",
                    "Speed 12",
                ),
                book.chapters[0].text.lines(),
            )
        }
        val picture = ImportedBook.read("chrome.pdf", madeBook("chrome.pdf")).chapters[1].images.single().bytes
        assertTrue(BookBytes.isPictureAt(picture, 0))
    }

    /* A newer Kindle file holds every page whole, title and all, and its
       styles behind the last one. */
    @Test
    fun `a kindle book made by Calibre holds the story and nothing else`() {
        val book = ImportedBook.read("gate.azw3", madeBook("calibre.azw3"))
        assertEquals(listOf("The Gate", "Ada Lovelace"), listOf(book.title, book.author))
        assertEquals(listOf("Chapter 1", "Chapter 2"), book.chapters.map { it.title })
        assertFalse(book.chapters.any { it.text.contains("The Gate") })
        assertTrue(book.chapters[0].text.endsWith("Strength 10\nSpeed 12"))
        /* Calibre ends the book with its own list of the chapters */
        assertTrue(book.chapters[1].text.endsWith("Then it stopped.\nTable of Contents\nChapter 1\nChapter 2"))
    }

    /* A book file wraps its lines where it likes. Each line kept is one the
       reader shows and reads aloud as a paragraph of its own. */
    @Test
    fun `a paragraph wrapped in the file is one line`() {
        val epub = javaClass.getResourceAsStream("/pages/bdebooks/the-blue-castle-by-l-m-montgomery.epub")!!.readBytes()
        val first = ImportedBook.read("x.epub", epub).chapters.first { it.title == "CHAPTER I" }.text.lines()
        assertTrue(first[2], first[2].startsWith("If it had not rained on a certain May morning Valancy Stirling’s whole life"))
        val verse = epub(listOf("c1.html" to html("<h1>1</h1><p>$PROSE</p><pre>Go, little book,\nand wish to all</pre>")), emptyMap())
        assertTrue(ImportedBook.read("x.epub", verse).chapters.single().text.endsWith("Go, little book,\nand wish to all"))
    }

    /* Letters 5 wide on a page 100 wide, lines 12 apart. A cut word is whole
       when the book prints it whole elsewhere. */
    @Test
    fun `printed lines go on only where the next word had no room`() {
        fun line(i: Int, text: String, indent: Int = 0) =
            PdfLine(text, 10.0 + indent, 10.0 + indent + text.length * 5, 700.0 - 12 * i, 10.0)
        val page = listOf(
            line(0, "The gate to the win-"), line(1, "dow was shut."),
            line(2, "A window, banner-"), line(3, "hung, was open."),
            line(4, "Then he left."),
            line(5, "He waited for a time"), line(6, "It rained.", indent = 10),
            line(7, "He read the Anglo-", indent = 10), line(8, "Saxon poem."),
        )
        assertEquals(
            listOf(
                "The gate to the window was shut.", "A window, banner-hung, was open.", "Then he left.",
                "He waited for a time", "It rained.", "He read the Anglo-Saxon poem.",
            ),
            PdfLines(listOf(page)).text(page).lines(),
        )
    }

    private fun madeBook(name: String) = javaClass.getResourceAsStream("/books/$name")!!.readBytes()

    /* Many files list every picture of the book on every page. */
    @Test
    fun `a page has only the pictures it draws`() {
        val pdf = String(pdfPage("($PROSE) Tj", listOf(jpeg(48), jpeg(64))), Charsets.ISO_8859_1).replace("/Im1 Do", "/Im9 Do")
        val page = ImportedBook.read("x.pdf", pdf.toByteArray(Charsets.ISO_8859_1)).chapters.single()
        assertEquals(listOf(48), page.images.map { it.bytes.size })
    }

    /* img2pdf and LaTeX put a PNG's rows in as they are. */
    @Test
    fun `a picture packed as png rows is kept`() {
        val rows = String(packed(byteArrayOf(2, 1, 2, 3, 2, 0, 0, 0)), Charsets.ISO_8859_1)
        val pdf = "%PDF-1.4\n6 0 obj\n<< /Subtype /Image /Width 1 /Height 2 /BitsPerComponent 8 /ColorSpace /DeviceRGB " +
            "/Filter /FlateDecode /DecodeParms << /Predictor 15 /Colors 3 /Columns 1 >> /Length ${rows.length} >>\n" +
            "stream\n$rows\nendstream\nendobj\n"
        val picture = PdfFile(pdf.toByteArray(Charsets.ISO_8859_1)).pictures().single()
        assertTrue(String(picture, Charsets.ISO_8859_1).contains("IDAT$rows"))
    }

    /* A font without a table names its joined and accented letters, as
       LaTeX does. */
    @Test
    fun `letters named by the font are read`() {
        val pdf = "%PDF-1.4\n3 0 obj\n<< /Type /Page /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>\nendobj\n" +
            "5 0 obj\n<< /Type /Font /Subtype /Type1 /Encoding << /Differences [ 2 /fi /fl /eacute /uni1EA0 ] >> >>\nendobj\n"
        val text = "BT /F1 10 Tf (\\002nd the o\\003oor, caf\\004 \\005) Tj 0 -14 Td ($PROSE) Tj ET"
        assertEquals(
            "find the ofloor, café Ạ",
            onlyChapter(pdf + "4 0 obj\n<< /Length ${text.length} >>\nstream\n$text\nendstream\nendobj\n").lineSequence().first(),
        )
    }

    /* Newer files pack their pages and fonts together in one stream. */
    @Test
    fun `a pdf with its pages packed away is read`() {
        val text = "BT ($PROSE) Tj ET"
        val page = "<< /Type /Page /Contents 4 0 R >>"
        val pack = "3 0 $page"
        val pdf = "%PDF-1.5\n9 0 obj\n<< /Type /ObjStm /N 1 /First 4 /Length ${pack.length} >>\nstream\n$pack\nendstream\nendobj\n" +
            "4 0 obj\n<< /Length ${text.length} >>\nstream\n$text\nendstream\nendobj\n"
        assertEquals(PROSE.trim(), onlyChapter(pdf))
    }

    @Test
    fun `only a name the app gave a chapter stands in for its first line`() {
        assertEquals("Page 110", ImportedBook.givenName("Chapter 110 - Page 110.txt"))
        for (name in listOf("Opening", ImportedBook.pageName(110))) {
            assertEquals(name, ImportedBook.givenName(ImportedBook.chapterFileName(0, name)))
        }
        assertNull(ImportedBook.givenName("Chapter 110.txt"))
        assertNull(ImportedBook.givenName("Chapter 3 - Prologue.txt"))
        assertNull(ImportedBook.givenName("Chapter 3 - Page 12 of the diary.txt"))
    }

    @Test
    fun `a pdf page keeps every picture on that page`() {
        val a = jpeg(48)
        val b = jpeg(64)
        val text = "($PROSE) Tj"
        val book = ImportedBook.read("notes.pdf", pdfPage(text, listOf(a, b)))
        assertEquals(1, book.chapters.size)
        assertTrue(book.byPage)
        val file = ImportedBook.chapterFileName(0, book.chapters[0].title)
        assertEquals("Chapter 1 - Page 1.txt", file)
        assertEquals("Page 1", ImportedBook.givenName(file))
        assertEquals(listOf(a.size, b.size), book.chapters[0].images.map { it.bytes.size })
    }

    /* The credit line under the cover of a real PDF, as its page draws it:
       every word three or four times, a hair's breadth apart, for a shadow. */
    @Test
    fun `shadowed words in a pdf are read once`() {
        val credit = """
            /TT4 1 Tf
            15.96 0 0 15.96 167.52 90.6003 Tm
            [(Conv)-7.9(e)6.4(r)-1.3(t)-6.2(e)6.4(d to )]TJ
            -0.015 -0.015 TD
            [(Conv)-7.9(e)6.4(r)-1.3(t)-6.2(e)6.4(d to )]TJ
            0.015 0 TD
            [(Conv)-7.9(e)6.4(r)-1.3(t)-6.2(e)6.4(d to )]TJ
            -0.015 0.015 TD
            [(Conv)-7.9(e)6.4(r)-1.3(t)-6.2(e)6.4(d to )-15.1(\223)]TJ
            8.0075 -0.015 TD
            (\223)Tj
            0.015 0 TD
            (\223)Tj
            -0.015 0.015 TD
            [(\223P)14.6(D)12.7(F)]TJ
            0.5414 -0.015 TD
            (PDF)Tj
            0.015 0 TD
            (PDF)Tj
            -0.015 0.015 TD
            [(PDF)-15.6(\224)-0.1( b)24.3(y)-1.7( )]TJ
            2.3383 -0.015 TD
            [(\224 b)24.4(y)-1.6( )]TJ
            0.015 0 TD
            [(\224 b)24.4(y)-1.6( )]TJ
            -0.015 0.015 TD
            [(\224 b)24.4(y)-1.6( )-15.1(-)]TJ
            2.2932 -0.015 TD
            (--)Tj
            0 0.015 TD
            [(-)-15(>)-0.4(MKM<)]TJ
            0.2256 -0.015 TD
            (>MKM<)Tj
            0.015 0 TD
            (>MKM<)Tj
            -0.015 0.015 TD
            [(>MKM<)-15.3(-)]TJ
            3.7519 -0.015 TD
            (--)Tj
            0 0.015 TD
            (- )Tj
            0.2256 -0.015 TD
            (  )Tj
            0 0.015 TD
            ( )Tj
        """.trimIndent()
        val book = ImportedBook.read("dune.pdf", pdfPage("$credit\n0 -2 TD\n($PROSE) Tj", emptyList()))
        assertEquals(
            "Converted to \u201cPDF\u201d by ->MKM<-",
            book.chapters.single().text.lineSequence().first(),
        )
    }

    @Test
    fun `words a pdf repeats on purpose stay`() {
        val text = "/F1 12 Tf 12 0 0 12 66 700 Tm (no ) Tj 20 0 Td (no ) Tj 0 -14 Td (no) Tj 0 -14 Td ($PROSE) Tj"
        val book = ImportedBook.read("no.pdf", pdfPage(text, emptyList()))
        assertTrue(book.chapters.single().text.startsWith("no no\nno\nRain"))
    }

    /* Losing a word is worse than reading one twice. */
    @Test
    fun `different words a hair apart all stay`() {
        assertEquals("HelloHi", firstLine("(Hello) Tj 0.2 0 Td (Hi) Tj"))
        assertEquals(
            "The quick brownfox jumpsThe lazy dog",
            firstLine("(The quick brown) Tj 0.02 0 Td (fox jumps) Tj 0.02 0 Td (The lazy dog) Tj"),
        )
    }

    @Test
    fun `the fuller of two prints stays`() {
        assertEquals("Tomb Next", firstLine("(Tom) Tj 0.2 0 Td (Tomb) Tj 30 0 Td (Next) Tj"))
        assertEquals("Tomb Next", firstLine("(Tomb) Tj 0.2 0 Td (Tom) Tj 30 0 Td (Next) Tj"))
        assertEquals("Tomb Next", firstLine("(Tom) Tj 0.2 0 Td (Tomb) Tj 0.2 0 Td (Tom) Tj 30 0 Td (Next) Tj"))
        assertEquals("the b is the next word's own", "Tomb bye", firstLine("(Tomb) Tj 0.2 0 Td (Tom) Tj 30 0 Td (bye) Tj"))
    }

    @Test
    fun `the mask of a see-through picture is not a picture`() {
        val shown = imageObj(5, jpeg(48)).replace("/Width 1", "/SMask 6 0 R /Width 1")
        val pdf = ("%PDF-1.4\n" + shown + imageObj(6, jpeg(64))).toByteArray(Charsets.ISO_8859_1)
        assertEquals(listOf(48), PdfFile(pdf).pictures().map { it.size }.toList())
    }

    /* The object layout older Acrobat versions write: nothing between "obj"
       and what it holds, and a page's drawing cut into streams mid-line. */
    @Test
    fun `a page cut into streams reads as one`() {
        fun stream(id: Int, data: String) =
            "$id 0 obj<</Length ${data.length}>>stream\n$data\nendstream\nendobj\n"
        val pdf = "%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>\nendobj\n" +
            "2 0 obj<</Type/Pages/Count 1/Kids[3 0 R]>>\nendobj\n" +
            stream(5, "(road.) Tj 0 -14 Td ($PROSE) Tj ET") +
            stream(4, "BT /F1 12 Tf (Rain hit the ) Tj") +
            "3 0 obj<</Type/Page/Parent 2 0 R/Contents[4 0 R 5 0 R]>>\nendobj\n"
        assertEquals("Rain hit the road.", onlyChapter(pdf).lineSequence().first())
    }

    /* Saving an edit adds the changed object to the end of the file. */
    @Test
    fun `an edited pdf reads as last saved`() {
        val old = "BT (An older line.) Tj 0 -14 Td ($PROSE) Tj ET"
        val new = "BT (The corrected line.) Tj 0 -14 Td ($PROSE) Tj ET"
        fun content(data: String) = "4 0 obj\n<< /Length ${data.length} >>\nstream\n$data\nendstream\nendobj\n"
        val pdf = "%PDF-1.4\n2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n" +
            "3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>\nendobj\n" + content(old) + content(new)
        assertEquals("The corrected line.", onlyChapter(pdf).lineSequence().first())
    }

    /* How ReportLab packs a page: compressed, then written as plain letters. */
    @Test
    fun `filters are undone in the order the file lists them`() {
        val packed = String(packed("BT ($PROSE) Tj ET".toByteArray()), Charsets.ISO_8859_1)
        val hex = packed.map { "%02x".format(it.code) }.joinToString("") + ">"
        val by85 = base85(packed.toByteArray(Charsets.ISO_8859_1))
        for ((filter, data) in listOf("/ASCIIHexDecode" to hex, "/ASCII85Decode" to by85)) {
            val pdf = "%PDF-1.4\n2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n" +
                "3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>\nendobj\n" +
                "4 0 obj\n<< /Filter [ $filter /FlateDecode ] /Length ${data.length} >>\nstream\n$data\nendstream\nendobj\n"
            assertEquals(filter, PROSE.trim(), onlyChapter(pdf))
        }
    }

    @Test
    fun `a locked pdf without a trailer says it is locked`() {
        val pdf = "%PDF-1.6\n3 0 obj\n<< /Type /Page /Contents 4 0 R >>\nendobj\n" +
            "9 0 obj\n<< /Type /XRef /Encrypt 8 0 R /Length 2 >>\nstream\nab\nendstream\nendobj\n"
        val said = assertThrows(ImportedBook.CannotRead::class.java) {
            ImportedBook.read("x.pdf", pdf.toByteArray(Charsets.ISO_8859_1))
        }
        assertEquals(ImportedBook.LOCKED, said.message)
    }

    private fun onlyChapter(pdf: String): String =
        ImportedBook.read("x.pdf", pdf.toByteArray(Charsets.ISO_8859_1)).chapters.single().text

    private fun packed(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(out).use { it.write(b) }
        return out.toByteArray()
    }

    private fun base85(data: ByteArray): String = data.toList().chunked(4).joinToString("", postfix = "~>") { four ->
        val value = (four + List(4 - four.size) { 0.toByte() }).fold(0L) { sum, b -> sum * 256 + (b.toInt() and 0xFF) }
        val digits = generateSequence(value) { it / 85 }.take(5).map { '!' + (it % 85).toInt() }.toList().reversed()
        if (four.size == 4 && value == 0L) "z" else digits.joinToString("").take(four.size + 1)
    }

    /* The same PDF keeps each page's pictures in an object the page only
       points at, and its map as numbers into a table of colours. */
    @Test
    fun `a palette picture named through another object is found`() {
        fun packed(b: ByteArray) = String(this.packed(b), Charsets.ISO_8859_1)
        fun stream(id: Int, dict: String, data: String) =
            "$id 0 obj\n<< $dict /Length ${data.length} >>\nstream\n$data\nendstream\nendobj\n"
        val colours = byteArrayOf(1, 2, 3, 4, 5, 6)
        val pdf = "%PDF-1.3\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
            "2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n" +
            "3 0 obj\n<< /Type /Page /Parent 2 0 R /Resources 5 0 R /Contents 4 0 R >>\nendobj\n" +
            stream(4, "", "BT ($PROSE) Tj ET /Im1 Do") +
            "5 0 obj\n<< /XObject << /Im1 6 0 R >> >>\nendobj\n" +
            stream(
                6,
                "/Type /XObject /Subtype /Image /Width 2 /Height 2 /BitsPerComponent 8 " +
                    "/ColorSpace 7 0 R /Filter /FlateDecode",
                packed(byteArrayOf(0, 1, 1, 0)),
            ) +
            "7 0 obj\n[ \n/Indexed 9 0 R 1 8 0 R \n]\nendobj\n" +
            stream(8, "/Filter /FlateDecode", packed(colours)) +
            "trailer\n<< /Root 1 0 R >>\n%%EOF\n"
        val bytes = pdf.toByteArray(Charsets.ISO_8859_1)
        val picture = ImportedBook.read("map.pdf", bytes).chapters.single().images.single().bytes
        assertEquals("a palette png", 3, picture[25].toInt())
        assertTrue(String(picture, Charsets.ISO_8859_1).contains("PLTE" + String(colours, Charsets.ISO_8859_1)))
        assertTrue(picture.contentEquals(PdfFile(bytes).pictures().single()))
    }

    /* A Kindle picture record can carry bytes ahead of the picture; the
       picture is found at its offset and kept without them. */
    @Test
    fun `a kindle picture record is read from where the picture starts`() {
        val door = jpeg(50)
        val record = byteArrayOf(1, 2, 3, 4, 5, 6, 7) + door
        val text = "<html><body><h1>1</h1><p>$PROSE</p>" +
            "<img recindex=\"00001\" alt=\"A door\"></body></html>"
        val book = ImportedBook.read("door.mobi", kindle(listOf(text.toByteArray(Charsets.UTF_8)), listOf(record)))
        val images = book.chapters.flatMap { it.images }
        assertEquals(listOf("A door"), images.map { it.alt })
        assertTrue(images[0].bytes.contentEquals(door))
    }

    /* A book numbers its pictures by record, and a newer one writes the
       number in base 32: "000B" is the eleventh. */
    @Test
    fun `a kindle picture is the record its number says`() {
        val pictures = (1..11).map { jpeg(40 + it) }.toMutableList()
        pictures[1] = "FONT".toByteArray() + ByteArray(60)
        val text = "<h1>1</h1><p>$PROSE</p><img recindex=\"00003\" alt=\"third\">" +
            "<img src=\"kindle:embed:000B?mime=image/jpeg\" alt=\"eleventh\">" +
            "<img recindex=\"00002\" alt=\"a font\">"
        val book = ImportedBook.read("x.azw3", kindle(listOf(text.toByteArray()), pictures))
        assertEquals(
            listOf("third" to 43, "eleventh" to 51),
            book.chapters.flatMap { it.images }.map { it.alt to it.bytes.size },
        )
    }

    /* A letter cut by the end of a text record is finished at the end of
       that record and written again at the start of the next. The bytes
       added are counted by the lowest flag, after an index entry that ends
       with its own size, whose high bit is set. */
    @Test
    fun `kindle text joins across records without stray letters`() {
        val text = "<p>Mưa rơi trên mái nhà. $PROSE</p>".toByteArray(Charsets.UTF_8)
        val cut = text.indexOfFirst { it < 0 } + 1
        val first = text.copyOf(cut) + text[cut] + 1.toByte() + byteArrayOf(7, 0x82.toByte())
        val second = text.copyOfRange(cut, text.size) + 0.toByte() + 0x81.toByte()
        val book = ImportedBook.read("x.mobi", kindle(listOf(first, second), emptyList(), flags = 3, length = text.size))
        assertEquals("Mưa rơi trên mái nhà. $PROSE".trim(), book.chapters.single().text)
    }

    /* Palm database: record 0 is the PalmDOC + MOBI header (uncompressed,
       UTF-8), then the text records, then the picture records. */
    private fun kindle(
        text: List<ByteArray>,
        pictures: List<ByteArray>,
        flags: Int = 0,
        length: Int = text.sumOf { it.size },
    ): ByteArray {
        val rec0 = ByteArray(248)
        be16(1).copyInto(rec0, 0)
        be32(length).copyInto(rec0, 4)
        be16(text.size).copyInto(rec0, 8)
        "MOBI".toByteArray().copyInto(rec0, 16)
        be32(232).copyInto(rec0, 20)
        be32(65001).copyInto(rec0, 28)
        be32(1 + text.size).copyInto(rec0, 108)
        be16(flags).copyInto(rec0, 0xF2)
        val records = listOf(rec0) + text + pictures
        val out = ByteArrayOutputStream()
        val head = ByteArray(78)
        "BOOKMOBI".toByteArray().copyInto(head, 60)
        be16(records.size).copyInto(head, 76)
        out.write(head)
        var at = 78 + records.size * 8
        for (r in records) {
            out.write(be32(at))
            out.write(be32(0))
            at += r.size
        }
        for (r in records) out.write(r)
        return out.toByteArray()
    }

    private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun be32(v: Int) =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun html(body: String) = """
        <html><head><title>The Trilogy</title></head><body>$body</body></html>
    """.trimIndent().toByteArray()

    private fun epub(
        docs: List<Pair<String, ByteArray>>,
        images: Map<String, ByteArray>,
        ncx: String? = null,
        details: String = "",
    ): ByteArray {
        val manifest = StringBuilder()
        if (ncx != null) manifest.append("""<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""")
        val spine = StringBuilder()
        docs.forEachIndexed { i, (name, _) ->
            manifest.append("""<item id="d$i" href="$name" media-type="application/xhtml+xml"/>""")
            spine.append("""<itemref idref="d$i"/>""")
        }
        images.keys.forEachIndexed { i, name ->
            val media = if (name.endsWith(".png")) "image/png" else "image/jpeg"
            manifest.append("""<item id="i$i" href="$name" media-type="$media"/>""")
        }
        val opf = """
            <package><metadata>
            <dc:title>The Trilogy</dc:title>
            <dc:creator>Ada Lovelace</dc:creator>$details
            </metadata><manifest>$manifest</manifest><spine>$spine</spine></package>
        """.trimIndent()
        val container = """
            <container><rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
            </rootfiles></container>
        """.trimIndent()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            fun put(name: String, bytes: ByteArray) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
            put("mimetype", "application/epub+zip".toByteArray())
            put("META-INF/container.xml", container.toByteArray())
            put("OEBPS/content.opf", opf.toByteArray())
            for ((name, bytes) in docs) put("OEBPS/$name", bytes)
            if (ncx != null) put("OEBPS/toc.ncx", ncx.toByteArray())
            for ((name, bytes) in images) put("OEBPS/$name", bytes)
        }
        return out.toByteArray()
    }

    /* The first line read from a page drawn by `ops`, in 10-point letters. */
    private fun firstLine(ops: String): String =
        ImportedBook.read("x.pdf", pdfPage("/F1 10 Tf $ops 0 -14 Td ($PROSE) Tj", emptyList()))
            .chapters.single().text.lineSequence().first()

    /* One page, two JPEG pictures named from its resource dictionary. */
    private fun pdfPage(text: String, images: List<ByteArray>): ByteArray {
        val drawn = images.indices.joinToString("") { " /Im$it Do" }
        val stream = "BT $text ET$drawn".toByteArray()
        val objs = ArrayList<String>()
        val xobj = StringBuilder()
        images.forEachIndexed { i, bytes ->
            val id = 5 + i
            xobj.append("/Im$i $id 0 R ")
            objs.add(imageObj(id, bytes))
        }
        val content = "4 0 obj\n<< /Length ${stream.size} >>\nstream\n${String(stream)}\nendstream\nendobj\n"
        val page = "3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R " +
            "/Resources << /XObject << $xobj >> >> >>\nendobj\n"
        val pages = "2 0 obj\n<< /Type /Pages /Count 1 /Kids [3 0 R] >>\nendobj\n"
        val catalog = "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n"
        val body = "%PDF-1.4\n$catalog$pages$page$content${objs.joinToString("")}" +
            "trailer\n<< /Root 1 0 R >>\n%%EOF\n"
        return body.toByteArray(Charsets.ISO_8859_1)
    }

    private fun imageObj(id: Int, jpeg: ByteArray): String {
        val head = "$id 0 obj\n<< /Type /XObject /Subtype /Image /Width 1 /Height 1 " +
            "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.size} >>\nstream\n"
        val tail = "\nendstream\nendobj\n"
        return head + String(jpeg, Charsets.ISO_8859_1) + tail
    }

    private fun jpeg(n: Int): ByteArray {
        val b = ByteArray(n)
        b[0] = 0xFF.toByte(); b[1] = 0xD8.toByte(); b[2] = 0xFF.toByte(); b[n - 1] = 0xD9.toByte()
        return b
    }

    private fun png(n: Int): ByteArray {
        val b = ByteArray(n)
        b[0] = 0x89.toByte(); b[1] = 'P'.code.toByte(); b[2] = 'N'.code.toByte(); b[3] = 'G'.code.toByte()
        return b
    }

    private companion object {
        val PROSE = "Rain hit the roof and the road and the windows, and nobody in the house said a word about it. ".repeat(40)
    }
}
