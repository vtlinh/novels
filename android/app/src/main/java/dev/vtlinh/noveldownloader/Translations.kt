package dev.vtlinh.noveldownloader

/* What becomes of a translation when the chapter it is filed under is about to
   be deleted as a duplicate — with no Android in it, so the rule can be
   exercised directly. It needs to be: getting this wrong destroys content the
   user paid an API to produce, and there is no getting it back.

   The situation is a library that has been through a renaming scheme. An older
   build named a chapter after the number the site printed and put the title in
   the filename — "Chapter 12 - Doi thanh nguoi khac toi se tran.txt" — and a
   newer one names it after its position in the site's listing, "Chapter
   12.txt". A folder downloaded across both ends up holding every chapter
   twice, and dedupeExtras removes the copy nothing points at once its BODY
   hash proves it is the same chapter as the one being kept.

   Removing it used to take its translation with it, by base name, which is
   right for a chapter the site has dropped and wrong here: translations were
   only ever written under the OLD names, so the copy being deleted is the one
   holding the English and the copy being kept has none. The novel lost its
   translation, chapter by chapter, at exactly the moment the duplicate was
   tidied away — and the reader then offered no language to switch to, because
   there was nothing left to switch to.

   So hand it over instead. The kept file is the same chapter, proved by its
   text, so the English filed against the old name is the English for the new
   one. */
object Translations {

    /* where a novel's translated chapters live, inside its own folder */
    const val DIR = "translated"

    /* One thing to do in translated/ */
    sealed class Move {
        /* the doomed chapter's translation becomes the kept chapter's */
        data class Rename(val from: String, val to: String) : Move()

        /* the kept chapter already has one — this is a genuine duplicate */
        data class Delete(val name: String) : Move()
    }

    /* A source and its translation compress independently, so either can be
       loose or gzipped and the pair need not agree. */
    private fun forms(base: String) = listOf(base, "$base.gz")

    /* Which kept chapter a translated leftover's English belongs to, when the
       BODY match could not answer.

       The body match is the strong evidence, but it has two blind spots the
       migration case walks straight into: the extractor drifts (the ad
       filter alone moves bytes in ~3% of chapters), and a refetch with
       compression on writes gzipped files whose on-disk sizes the candidate
       prefilter cannot compare against a loose legacy file. Either way the
       twin is missed, the handover never runs, the English stays filed under
       the legacy name — and the translator, which keys "already translated"
       on current filenames, buys the chapter again.

       The heading TITLE is the fallback identity: `title` is the leftover's,
       `keptTitles` maps each kept chapter's base name to its title, and
       `translated` is every base that already has English. The title must be
       UNIQUE among ALL keepers — not merely among the untranslated ones.
       Filtering the translated ones out of the match first read as a
       convenience and was a trap: a leftover whose TRUE owner is already
       translated then resolved onto the same-titled untranslated neighbour,
       and its English was served as that chapter's for good. A repeated
       title is ambiguous identity however the translations stand; only a
       sole bearer of the title may receive, and only if it has no English
       yet. No match is a fine answer: the leftover stays, and a later run
       with more evidence can still act. */
    fun rescueKeeper(
        title: String?,
        keptTitles: Map<String, String>,
        translated: Set<String>,
    ): String? {
        if (title.isNullOrEmpty()) return null
        val only = keptTitles.entries.filter { it.value == title }.singleOrNull() ?: return null
        return if (only.key !in translated) only.key else null
    }

    /* `present` is what translated/ holds, named as it is on disk.

       Nothing to do when the doomed chapter has no translation, which is the
       ordinary case — most of a library is untranslated, and this must not
       cost a rename for every duplicate tidied away. */
    fun handover(doomedBase: String, keeperBase: String, present: Set<String>): List<Move> {
        if (doomedBase == keeperBase) return emptyList()
        val doomed = forms(doomedBase).filter { it in present }
        if (doomed.isEmpty()) return emptyList()
        /* Either form counts as the keeper being translated already. Renaming
           onto a name that exists collides — and SAF answers a collision by
           MINTING "Chapter 12.txt (1).gz", a name no pattern in this app
           matches: the English would be neither the old chapter's nor the new
           one's, and invisible to every sweep that might have noticed. */
        val keeperHas = forms(keeperBase).any { it in present }
        return if (keeperHas) {
            doomed.map { Move.Delete(it) }
        } else {
            /* keep whichever suffix the file has: loose stays loose, gzipped
               stays gzipped, so the pair goes on compressing independently */
            doomed.map { Move.Rename(it, keeperBase + it.removePrefix(doomedBase)) }
        }
    }

    /* What a failure to reach a submitted batch says about its record.

       The record is the only handle on a batch that has already been paid
       for. Recovery used to treat every 4xx as "the batch is gone" and every
       other failure as one of five strikes, so a rotated API key (401/403), a
       rate limit (429), or five runs while offline deleted the record of a
       batch that was still sitting on the server — and its chapters were sent,
       and paid for, again.

       DROP  the server says the batch or its results no longer exist.
       KEEP  nothing was learned about the batch: try again later without
             counting it. The 29-day prune still bounds how long it lives.
       COUNT anything else — a request the server refused for what it was, or
             a failure on this side — one strike towards giving up. */
    enum class RecoveryVerdict { DROP, KEEP, COUNT }

    /* `httpCode` is the API's status when it answered; `transport` is a
       request that never got an answer (offline, timeout, dropped socket). */
    fun recoveryVerdict(httpCode: Int?, transport: Boolean): RecoveryVerdict = when {
        httpCode == 404 || httpCode == 410 -> RecoveryVerdict.DROP
        httpCode == 401 || httpCode == 403 || httpCode == 408 || httpCode == 429 -> RecoveryVerdict.KEEP
        httpCode != null && httpCode in 500..599 -> RecoveryVerdict.KEEP
        httpCode == null && transport -> RecoveryVerdict.KEEP
        else -> RecoveryVerdict.COUNT
    }

    /* Whether a failed status check, while waiting on a batch, is worth
       waiting out to the next poll. Narrower than KEEP on purpose: a 401/403
       keeps the record (a rotated key does not mean the batch is gone) but is
       not waited out, because no amount of waiting fixes a mistyped or
       revoked key — the wait asked every ten seconds until Stop instead of
       failing at once with the API's message. */
    fun worthWaitingOut(httpCode: Int?, transport: Boolean): Boolean = when {
        httpCode == null -> transport
        httpCode == 408 || httpCode == 429 -> true
        else -> httpCode in 500..599
    }
}
