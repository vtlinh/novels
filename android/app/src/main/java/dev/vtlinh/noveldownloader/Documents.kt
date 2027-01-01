package dev.vtlinh.noveldownloader

import java.io.IOException

/* Pasted-text documents live in `{root}/novel-documents` (or a leftover
   `{root}/documents` from the first builds), one file each. The rules that
   decide a file's title, whether it is one of ours, and which copy wins
   when a loose .txt sits beside its .gz are here so they can be tested
   without SAF. DocumentFiles does the walking. */
object Documents {

    /* Not "documents": that is Android's standard Documents folder, and the
       download tree can be a shared parent that already has one. Gzipping
       every .txt in there deletes the originals. */
    const val DIR = "novel-documents"
    /* First Documents-feature builds wrote here. Keep using it when the
       display name is exactly this — not "Documents", which is the user's. */
    const val LEGACY_DIR = "documents"
    const val UNTITLED = "Untitled"

    const val EXTRA_DOCUMENT = "document"
    const val EXTRA_FILE = "file"
    /* the file name an edit was just saved over, possibly under a new one:
       a reader already showing it must rebuild */
    const val EXTRA_REPLACED = "replaced"

    /* Names a novel must not take, and the compress pass must not treat as
       a novel folder. Broader than the pasted-text store: a novel titled
       Documents would otherwise write into the user's Documents directory. */
    fun isReservedDir(name: String) =
        name.equals(DIR, ignoreCase = true) || name.equals(LEGACY_DIR, ignoreCase = true)

    /* Folders we will list, write, gzip and delete in. Android's Documents
       directory matches isReservedDir but is not ours. */
    fun isStoreDir(name: String) =
        name.equals(DIR, ignoreCase = true) || name == LEGACY_DIR

    fun defaultTitle(date: String) = "Document $date"

    /* Empty (or whitespace-only) title on save becomes Untitled — a nameless
       file is one the provider refuses, and a blank row in the list has
       nothing to tap. */
    fun displayTitle(raw: String): String = raw.trim().ifEmpty { UNTITLED }

    fun stem(title: String): String =
        Extractor.sanitize(displayTitle(title)).ifEmpty { UNTITLED }

    fun plainName(stem: String) = "$stem.txt"

    fun slug(plainName: String) = "doc:${stemOf(plainName) ?: plainName}"

    /* A finished document: "Title.txt" or "Title.txt.gz". Half-written parts
       and a name that is only an extension are not documents. */
    fun stemOf(name: String): String? {
        if (name.startsWith(Zips.PART_HEAD)) return null
        val base = when {
            name.endsWith(".txt.gz") -> name.removeSuffix(".txt.gz")
            name.endsWith(".txt") -> name.removeSuffix(".txt")
            else -> return null
        }
        return base.ifEmpty { null }
    }

    fun isPlain(name: String): Boolean =
        stemOf(name) != null && name.endsWith(".txt")

    /* `wanted`, or the same with a number after it when a folder already has
       that name. Case does not tell names apart: phone storage takes "notes"
       and "Notes" for one file. */
    fun freeName(wanted: String, taken: Set<String>): String {
        fun free(name: String) = taken.none { it.equals(name, ignoreCase = true) }
        if (free(wanted)) return wanted
        var n = 2
        while (!free("$wanted ($n)")) n++
        return "$wanted ($n)"
    }

    /* The stem a document is saved under. One saved over keeps its own, or
       takes the new title, and only the other documents are in the way. */
    fun stemFor(title: String, current: String?, taken: Set<String>): String {
        val wanted = stem(title)
        return if (wanted == current) wanted else freeName(wanted, taken - setOfNotNull(current))
    }

    /* Same-name replace writes here first so a failed write cannot erase
       the original. The stem is never the one being replaced. */
    fun savingPlainName(plainName: String, takenNames: Set<String>): String {
        val stem = stemOf(plainName) ?: UNTITLED
        val taken = takenNames.mapNotNull { stemOf(it) }.toSet()
        return plainName(freeName("$stem.saving", taken))
    }

    /* Saves over the document `old`, under `name`: the same name, or the same
       but for its case. The new text is written to `sidecar` first. Deleting
       the original before the new bytes were down meant a failed
       create/open/rename (or a kill between the delete and the write) erased
       the only copy and then told the user the save had failed. Returns the
       name the text is under. */
    fun <T> saveOver(
        old: String,
        name: String,
        sidecar: String,
        write: (String) -> T,
        delete: (String) -> Boolean,
        stillThere: () -> Boolean,
        rename: (T) -> Boolean,
    ): String {
        val written = write(sidecar)
        /* When one of the document's two files would not go and it is the one
           that was being read, nothing has changed and the save failed. If it
           is an older copy left beside it, the sidecar is now the only place
           the text is right, and it carries on to its name. */
        if (!delete(old) && stillThere()) {
            delete(sidecar)
            throw IOException("could not replace $old")
        }
        /* The original is gone; until the rename takes, the sidecar is the
           document. */
        return if (rename(written)) name else sidecar
    }

    data class Item(val title: String, val ref: String) {
        val plainName get() = plainName(title)
    }

    /* Same rule as a novel folder: a loose .txt is the one just written, so
       it wins over its .gz twin; a known-empty loose file does not, because
       that is the stub an interrupted uncompress leaves behind. */
    fun resolve(files: List<Folder.Item>): List<Item> =
        files.filter { !it.isDir }.groupBy { stemOf(it.name) }.mapNotNull { (stem, copies) ->
            val looseFirst = copies.sortedBy { Zips.isGzName(it.name) }
            val pick = looseFirst.firstOrNull { it.size != 0L } ?: looseFirst.first()
            stem?.let { Item(it, if (Zips.isGzName(pick.name)) Zips.gzRef(pick.ref) else pick.ref) }
        }.sortedBy { it.title }
}
