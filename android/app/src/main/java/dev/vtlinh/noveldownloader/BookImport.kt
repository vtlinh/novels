package dev.vtlinh.noveldownloader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.InputStream

/* Copy a PDF, EPUB, or Kindle file into the library as an ordinary novel:
   one chapter file per piece, and each picture saved on the chapter it
   belonged to. The folder is registered before the chapters are written,
   so a library scan cannot adopt it as a book that still needs a website. */
object BookImport {

    fun import(
        ctx: Context,
        tree: Uri,
        source: Uri,
        displayName: String,
        onProgress: (String) -> Unit,
    ): String {
        val cr = ctx.contentResolver
        val bytes = cr.openInputStream(source)?.use { readCapped(it) }
            ?: throw ImportedBook.CannotRead(ImportedBook.OPEN)
        val book = ImportedBook.read(displayName, bytes)
        val folder = tree.toString()
        val store = DownloadStore.of(ctx)
        val taken = HashSet<String>()
        for (n in store.novels(folder)) taken.add(Ownership.normKey(n.slug))
        for (s in store.chapterSlugs(folder)) taken.add(Ownership.normKey(s))
        val slug = ImportedBook.uniqueSlug(ImportedBook.slugFor(book.title, displayName), taken)
        save(ctx, tree, book, slug, ImportedBook.urlFor(book.format), onProgress)
        onProgress("Looking for a cover…")
        if (book.format == ImportedBook.Format.PDF) {
            CoverPicks.saveFromPdf(ctx, slug, bytes)
        } else {
            CoverPicks.optional { BookCoverFetch.fromFile(ctx, slug, bytes, displayName) }
        }
        return ImportedBook.summary(book.title, book.chapters.size, book.byPage)
    }

    /* A book already read out of its file, saved as the novel `slug` under
       `url`: a folder of its own, registered before the chapters are
       written, and all of it taken back if any chapter fails to save. */
    fun save(
        ctx: Context,
        tree: Uri,
        book: ImportedBook.Book,
        slug: String,
        url: String,
        onProgress: (String) -> Unit,
    ) {
        val cr = ctx.contentResolver
        val folder = tree.toString()
        val store = DownloadStore.of(ctx)
        val rootId = Saf.rootId(tree)
        val takenNames = Saf.children(cr, tree, rootId, includeSize = false).map { it.name }.toSet()
        val wanted = Documents.freeName(Extractor.folderName(book.title, slug), takenNames)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        val made = DocumentsContract.createDocument(
            cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, wanted,
        ) ?: throw ImportedBook.CannotRead(ImportedBook.SAVE)
        val dirId = DocumentsContract.getDocumentId(made)
        val dirName = Zips.docName(cr, made) ?: wanted
        store.registerNovel(folder, slug, url, book.title, System.currentTimeMillis())
        store.setDirName(folder, slug, dirName)
        store.claimFolderName(folder, dirName, slug)
        try {
            writeChapters(ctx, tree, dirId, folder, slug, dirName, book, onProgress)
        } catch (e: Exception) {
            try { DocumentsContract.deleteDocument(cr, made) } catch (ex: Exception) {}
            try { store.setChapterOrder(folder, slug, emptyList()) } catch (ex: Exception) {}
            try { store.clear(folder, slug) } catch (ex: Exception) {}
            try { store.removeNovel(folder, slug) } catch (ex: Exception) {}
            try { store.releaseFolderName(folder, slug) } catch (ex: Exception) {}
            if (e is ImportedBook.CannotRead) throw e
            throw ImportedBook.CannotRead(ImportedBook.SAVE)
        }
    }

    private fun writeChapters(
        ctx: Context,
        tree: Uri,
        dirId: String,
        folder: String,
        slug: String,
        dirName: String,
        book: ImportedBook.Book,
        onProgress: (String) -> Unit,
    ) {
        val cr = ctx.contentResolver
        val store = DownloadStore.of(ctx)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, dirId)
        val compress = Compression.enabled(ctx)
        val names = ArrayList<String>(book.chapters.size)
        book.chapters.forEachIndexed { i, ch ->
            onProgress("Saving ${i + 1} of ${book.chapters.size}…")
            val file = ImportedBook.chapterFileName(i, ch.title)
            val body = ch.text.ifBlank { ch.title.ifBlank { " " } }
            DocumentFiles.writeText(cr, parent, file, body, compress)
            names.add(file)
            if (ch.images.isNotEmpty()) {
                ChapterImages.saveImported(
                    ctx, folder, dirName, slug, file,
                    ch.images.map { it.bytes to it.alt },
                )
            }
        }
        store.setNovelInfo(
            folder, slug,
            author = book.author.ifBlank { null },
            description = book.description.ifBlank { null },
        )
        store.setDiskCount(folder, slug, names.size)
        store.updateNovelCheck(folder, slug, names.size, true)
        store.setChapterOrder(folder, slug, names)
    }

    /* A book file read whole, refused past the size the library takes. */
    internal fun readCapped(input: InputStream): ByteArray {
        val bytes = BookBytes.readLimited(input, ImportedBook.MAX_BYTES)
            ?: throw ImportedBook.CannotRead(ImportedBook.TOO_BIG)
        if (bytes.isEmpty()) throw ImportedBook.CannotRead(ImportedBook.EMPTY)
        return bytes
    }
}
