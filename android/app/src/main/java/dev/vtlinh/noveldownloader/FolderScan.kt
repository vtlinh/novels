package dev.vtlinh.noveldownloader

/* Which folders in the library belong to a novel on record, and what to call
   the ones that don't. */
object FolderScan {

    /* A novel on record, and the folder it is expected in. */
    class Home(val slug: String, val dir: String, val title: String)

    /* best-effort slug from a folder name: novel folders are the sanitized
       title ("English (Vietnamese)" once translated — the Vietnamese part is
       what matches the site slug) */
    fun slugOf(folderName: String): String {
        val vn = Regex("\\(([^)]+)\\)\\s*$").find(folderName)?.groupValues?.get(1) ?: folderName
        return slugFrom(vn)
    }

    fun slugFrom(name: String) =
        Extractor.sanitize(name).lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    /* Folder name to the slug of the novel living in it. A novel whose own
       folder is there has no other: a second one under a similar name is
       somebody's leftover and belongs to nobody. Only a novel whose folder is
       gone is looked for by its title, then by its slug, each of them in one
       folder at most ("Heaven s Path" is the site's "heavens-path"). */
    fun owners(dirs: Set<String>, homes: List<Home>): Map<String, String> {
        val owners = HashMap<String, String>()
        for (h in homes) if (h.dir in dirs) owners[h.dir] = h.slug
        val homeless = homes.filterTo(ArrayList()) { it.dir !in dirs }
        fun settle(matches: (Home, String) -> Boolean) {
            for (name in dirs) {
                if (name in owners) continue
                val home = homeless.firstOrNull { matches(it, name) } ?: continue
                homeless.remove(home)
                owners[name] = home.slug
            }
        }
        settle { home, name -> home.title == name }
        settle { home, name -> Ownership.sameSlug(home.slug, slugOf(name)) }
        return owners
    }

    /* Whether a novel on record might still be looked for under this name. */
    fun wanted(folderName: String, homes: List<Home>): Boolean {
        val slug = slugOf(folderName)
        return homes.any { it.title == folderName || Ownership.sameSlug(it.slug, slug) }
    }

    /* A slug no novel has yet. Once the short one is taken, by another folder
       of the same book or by a novel marked as garbage, it is one no site uses:
       a check guesses a novel's page from its slug, and "title-2" is another
       book there. */
    fun freeSlug(folderName: String, takenNorms: Set<String>): String {
        val short = slugOf(folderName)
        if (short.isNotEmpty() && Ownership.normKey(short) !in takenNorms) return short
        return ImportedBook.uniqueSlug("folder-" + slugFrom(folderName).ifEmpty { "novel" }, takenNorms)
    }
}
