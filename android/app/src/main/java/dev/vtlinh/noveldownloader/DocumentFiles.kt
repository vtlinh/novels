package dev.vtlinh.noveldownloader

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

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

    /* Throws when the folder cannot be read, which is not the same as having
       no documents. */
    fun list(ctx: Context, treeUri: Uri): List<Documents.Item> {
        val cr = ctx.contentResolver
        return items(cr, treeUri, storeId(cr, treeUri) ?: return emptyList())
    }

    private fun items(cr: ContentResolver, treeUri: Uri, dirId: String): List<Documents.Item> =
        Documents.resolve(children(cr, treeUri, dirId, includeSize = true).map { it.toItem() })

    private fun children(cr: ContentResolver, treeUri: Uri, dirId: String, includeSize: Boolean = false) =
        Saf.childrenOrNull(cr, treeUri, dirId, includeSize) ?: throw IOException("could not read the folder")

    private fun find(ctx: Context, treeUri: Uri, plainName: String) =
        list(ctx, treeUri).firstOrNull { it.plainName == plainName }

    fun read(ctx: Context, treeUri: Uri, plainName: String): String? {
        val item = find(ctx, treeUri, plainName) ?: return null
        return Zips.readRef(ctx.contentResolver, treeUri, item.ref)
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
        return try {
            val dirId = storeId(cr, treeUri) ?: createStore(cr, treeUri) ?: return null
            val current = replacing?.let { Documents.stemOf(it) }
            val stored = items(cr, treeUri, dirId)
            val stem = Documents.stemFor(title, current, stored.map { it.title }.toSet())
            val name = Documents.plainName(stem)
            val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, dirId)
            val save = { to: String -> Zips.writeText(cr, parent, to, text, Compression.enabled(ctx)) }
            /* the same file even when only the case of the title changed */
            if (replacing != null && stem.equals(current, ignoreCase = true)) {
                val read = stored.firstOrNull { it.plainName == replacing }
                return Documents.saveOver(
                    replacing, name,
                    sidecar = Documents.savingPlainName(name, stored.map { it.plainName }.toSet()),
                    write = save,
                    delete = { deleteNamed(cr, treeUri, dirId, it) },
                    stillThere = { read != null && Saf.exists(cr, treeUri, Zips.gzDocId(read.ref)) },
                    rename = { written -> rename(cr, treeUri, written, name) },
                )
            }
            save(name)
            if (replacing != null) deleteNamed(cr, treeUri, dirId, replacing)
            name
        } catch (e: Exception) {
            null
        }
    }

    /* Throws, as list does, when the folder cannot be read. */
    fun delete(ctx: Context, treeUri: Uri, plainName: String): Boolean {
        val cr = ctx.contentResolver
        val dirId = storeId(cr, treeUri) ?: return true
        return deleteNamed(cr, treeUri, dirId, plainName)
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
            children(cr, treeUri, parentId)
        } catch (e: Exception) {
            return false
        }
        var failed = false
        for (n in listOf(plainName, "$plainName.gz")) {
            val f = kids.firstOrNull { !it.isDir && it.name == n } ?: continue
            val ok = Saf.delete(cr, treeUri, f.docId)
            /* a refusal also comes back for a file that went on its own */
            if (!ok && Saf.exists(cr, treeUri, f.docId)) failed = true
        }
        return !failed
    }

    private fun storeId(cr: ContentResolver, treeUri: Uri): String? {
        val stores = children(cr, treeUri, Saf.rootId(treeUri)).filter { it.isDir && Documents.isStoreDir(it.name) }
        /* the current name before the one of the first builds */
        return (stores.firstOrNull { it.name != Documents.LEGACY_DIR } ?: stores.firstOrNull())?.docId
    }

    private fun createStore(cr: ContentResolver, treeUri: Uri): String? {
        val made = createDir(cr, treeUri, Documents.DIR) ?: return null
        val got = Zips.docName(cr, made)
        /* A taken name is minted, not refused. If something else already
           owns "novel-documents", do not write into the minted sibling. */
        if (got != null && !got.equals(Documents.DIR, ignoreCase = true)) {
            Saf.delete(cr, made)
            return null
        }
        return DocumentsContract.getDocumentId(made)
    }

    /* A new folder at the top of the library. */
    internal fun createDir(cr: ContentResolver, treeUri: Uri, name: String): Uri? {
        val top = DocumentsContract.buildDocumentUriUsingTree(treeUri, Saf.rootId(treeUri))
        return DocumentsContract.createDocument(cr, top, DocumentsContract.Document.MIME_TYPE_DIR, name)
    }

    private fun rename(cr: ContentResolver, treeUri: Uri, written: Uri, name: String): Boolean {
        val landed = Zips.docName(cr, written) ?: return false
        val ending = if (landed.endsWith(".gz")) ".gz" else ""
        return Saf.rename(cr, treeUri, DocumentsContract.getDocumentId(written), name + ending) != null
    }
}
