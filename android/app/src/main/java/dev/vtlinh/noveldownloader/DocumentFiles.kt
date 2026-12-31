package dev.vtlinh.noveldownloader

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/* SAF I/O for the documents folder. The naming rules live in Documents. */
object DocumentFiles {

    fun openReader(ctx: Context, title: String, plainName: String, replaced: String? = null) {
        ReaderActivity.open(
            ctx,
            Intent(ctx, ReaderActivity::class.java)
                .putExtra(Documents.EXTRA_DOCUMENT, true)
                .putExtra(Documents.EXTRA_FILE, plainName)
                .apply { replaced?.let { putExtra(Documents.EXTRA_REPLACED, it) } }
                .putExtra("dir", Documents.DIR)
                .putExtra("title", title)
                .putExtra("start", plainName)
                .putExtra("slug", Documents.slug(plainName)),
        )
    }

    fun list(ctx: Context, treeUri: Uri): List<Documents.Item> {
        val cr = ctx.contentResolver
        val dir = dirEntry(cr, treeUri, create = false) ?: return emptyList()
        return try { items(cr, treeUri, dir.docId) } catch (e: Exception) { emptyList() }
    }

    private fun items(cr: ContentResolver, treeUri: Uri, dirId: String): List<Documents.Item> =
        Documents.resolve(Saf.children(cr, treeUri, dirId).map { Folder.Item(it.name, it.docId, it.isDir, it.size) })

    private fun find(ctx: Context, treeUri: Uri, plainName: String) =
        list(ctx, treeUri).firstOrNull { it.plainName == plainName }

    fun read(ctx: Context, treeUri: Uri, plainName: String): String? {
        val item = find(ctx, treeUri, plainName) ?: return null
        return if (item.compressed) {
            Zips.readGz(ctx.contentResolver, treeUri, Zips.gzDocId(item.ref))
        } else {
            Saf.readText(ctx.contentResolver, treeUri, item.ref)
        }
    }

    fun chapters(
        ctx: Context,
        treeUri: Uri,
        plainName: String,
    ): ChapterListActivity.Companion.Chapters {
        val refs = listOfNotNull(find(ctx, treeUri, plainName)).associate { it.plainName to it.ref }
        return ChapterListActivity.Companion.Chapters(refs.keys.toList(), refs, emptyMap())
    }

    /* Returns the .txt name actually written (may be numbered if the title
       collided), or null on failure. `replacing` is the current .txt name
       when saving over an existing document — that stem is not treated as
       taken, and its files are removed once the new one is down. */
    fun write(
        ctx: Context,
        treeUri: Uri,
        title: String,
        text: String,
        replacing: String? = null,
    ): String? {
        val cr = ctx.contentResolver
        val dir = dirEntry(cr, treeUri, create = true) ?: return null
        return try {
            val current = replacing?.let { Documents.stemOf(it) }
            val stored = items(cr, treeUri, dir.docId)
            val stem = Documents.stemFor(title, current, stored.map { it.title }.toSet())
            val name = Documents.plainName(stem)
            val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, dir.docId)
            val save = { to: String -> writeText(cr, parent, to, text, Compression.enabled(ctx)) }
            /* the same file even when only the case of the title changed */
            if (replacing != null && stem.equals(current, ignoreCase = true)) {
                return overwrite(cr, treeUri, dir.docId, stored, replacing, name, save)
            }
            save(name)
            if (replacing != null) deleteNamed(cr, treeUri, dir.docId, replacing)
            name
        } catch (e: Exception) {
            null
        }
    }

    fun delete(ctx: Context, treeUri: Uri, plainName: String): Boolean {
        val cr = ctx.contentResolver
        val dir = dirEntry(cr, treeUri, create = false) ?: return true
        return deleteNamed(cr, treeUri, dir.docId, plainName)
    }

    /* Already gone is success — the reader is about to leave either way, and
       treating a missing file as failure stranded the user on a ghost page. */
    private fun deleteNamed(
        cr: ContentResolver,
        treeUri: Uri,
        parentId: String,
        plainName: String,
    ): Boolean {
        val kids = try {
            Saf.children(cr, treeUri, parentId, includeSize = false)
        } catch (e: Exception) {
            return false
        }
        var failed = false
        for (n in listOf(plainName, "$plainName.gz")) {
            val f = kids.firstOrNull { !it.isDir && it.name == n } ?: continue
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, f.docId)
            val ok = try { DocumentsContract.deleteDocument(cr, uri) } catch (e: Exception) { false }
            /* a refusal also comes back for a file that went on its own */
            if (!ok && Saf.exists(cr, treeUri, f.docId)) failed = true
        }
        return !failed
    }

    private fun dirEntry(cr: ContentResolver, treeUri: Uri, create: Boolean): Saf.Entry? {
        val kids = try {
            Saf.children(cr, treeUri, Saf.rootId(treeUri), includeSize = false)
        } catch (e: Exception) {
            emptyList()
        }
        /* Prefer the current store name. Fall back only to an exact
           "documents" leftover — not "Documents", which is the user's. */
        kids.firstOrNull { it.isDir && it.name.equals(Documents.DIR, ignoreCase = true) }?.let { return it }
        kids.firstOrNull { it.isDir && it.name == Documents.LEGACY_DIR }?.let { return it }
        if (!create) return null
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, Saf.rootId(treeUri))
        val made = try {
            DocumentsContract.createDocument(
                cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, Documents.DIR,
            )
        } catch (e: Exception) { null } ?: return null
        val id = try { DocumentsContract.getDocumentId(made) } catch (e: Exception) { null }
            ?: return null
        val got = try { Zips.docName(cr, made) } catch (e: Exception) { null }
        /* A taken name is minted, not refused. If something else already
           owns "novel-documents", do not write into the minted sibling. */
        if (got != null && !got.equals(Documents.DIR, ignoreCase = true)) {
            try { DocumentsContract.deleteDocument(cr, made) } catch (e: Exception) {}
            return null
        }
        return Saf.Entry(id, got ?: Documents.DIR, true)
    }

    /* Saves `text` as `name`, or as "`name`.gz" when `compress` is on and the
       compressed file can be written. Half a file never carries the name;
       see Zips.writeUnder. Throws IOException when neither can be written. */
    internal fun writeText(cr: ContentResolver, parent: Uri, name: String, text: String, compress: Boolean): Uri =
        (if (compress) Zips.writeGzDoc(cr, parent, "$name.gz", text) else null)
            ?: Zips.writeUnder(cr, parent, Zips.partName(name), name, "text/plain") {
                it.write(text.toByteArray(Charsets.UTF_8))
            }

    /* Saves over `old`, under `name`: the same name, or the same but for its
       case. The new text is written to a sidecar first. Deleting the original
       before the new bytes were down meant a failed create/open/rename (or a
       kill between the delete and the write) erased the only copy and then
       told the user the save had failed. Returns the name the text is under. */
    private fun overwrite(
        cr: ContentResolver,
        treeUri: Uri,
        dirId: String,
        stored: List<Documents.Item>,
        old: String,
        name: String,
        save: (String) -> Uri,
    ): String {
        val sidecar = Documents.savingPlainName(name, stored.map { it.plainName }.toSet())
        val written = save(sidecar)
        if (!deleteNamed(cr, treeUri, dirId, old)) {
            /* One of the document's two files would not go. If it is the one
               that was being read, nothing has changed and the save failed.
               If it is an older copy left beside it, the sidecar is now the
               only place the text is right, and it carries on to its name. */
            val before = stored.firstOrNull { it.plainName == old }
            if (before != null && Saf.exists(cr, treeUri, Zips.gzDocId(before.ref))) {
                deleteNamed(cr, treeUri, dirId, sidecar)
                throw java.io.IOException("could not replace $old")
            }
        }
        /* The original is gone; until the rename takes, the sidecar is the
           document. */
        val landed = Zips.docName(cr, written) ?: return sidecar
        val ending = if (landed.endsWith(".gz")) ".gz" else ""
        val renamed = Saf.rename(cr, treeUri, DocumentsContract.getDocumentId(written), name + ending)
        return if (renamed != null) name else sidecar
    }
}
