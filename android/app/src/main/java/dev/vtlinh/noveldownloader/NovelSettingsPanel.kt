package dev.vtlinh.noveldownloader

import android.net.Uri
import android.provider.DocumentsContract
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* One novel's own settings: the Novel tab of the settings page
   (SettingsPage), reached from the ⚙ on its chapter list and from the
   reader's gear.

   A complete mark for a story the site never calls finished, two switches
   that outlive the screen — fetch new chapters without asking,
   and translate this novel whatever the app-wide switch says — auto-
   generated chapter images for this novel only, a TTS language pin so a
   novel the detector gets wrong is still read in the right voice, and two
   actions on the novel itself: check the site for chapters it has gained,
   and throw the whole thing away and download it again. */
class NovelSettingsPanel(
    private val host: AppCompatActivity,
    private val slug: String,
    private val dirName: String,
    private val title: String,
) {

    companion object {
        private const val MARK_COMPLETE_HELP =
            "Tick this when the story is finished but the website does not say so. " +
                "The app then treats it like any finished novel: it stops looking for " +
                "new chapters. Untick it to undo."
    }

    private val prefs = host.getSharedPreferences("app", android.content.Context.MODE_PRIVATE)
    private val store by lazy { DownloadStore.of(host) }
    private val folder: String? = prefs.getString("tree", null)

    val view: View = host.layoutInflater.inflate(R.layout.view_novel_settings, null)

    /* The reader listens here: a language picked on this tab has to reach
       the voice that is already reading. */
    var onTtsLang: ((String?) -> Unit)? = null

    /* False inside the reader: re-downloading deletes the chapters it is
       showing. The chapter list's ⚙ still offers it. */
    var allowRedownload: Boolean = true
        set(v) {
            field = v
            val fromFile = rec?.url?.let { ImportedBook.isImported(it) } == true
            find<View>(R.id.redownloadRow).visibility = if (v && !fromFile) View.VISIBLE else View.GONE
        }

    private fun <T : View> find(id: Int): T = view.findViewById(id)

    /* what the last load found, so the buttons don't have to ask again */
    private var rec: NovelRec? = null
    private var local = 0
    private var busy = false
    /* what sampleLanguage measured, kept across loads; written off the main
       thread by readState. Cleared wherever this panel replaces the chapters. */
    @Volatile private var knownLanguage: String? = null

    /* Help text behind each help icon. Some change with novel state (finished,
       already English); bindHelp shows whatever is current. Everyday words
       for what the reader will see — no Slack, API, selector, cadence, or
       formula talk. */
    private var markCompleteHelp = MARK_COMPLETE_HELP
    private var autoDownloadHelp =
        "Automatically download new chapters of this novel when they come out."
    private var translateHelp =
        "Translate this novel into English. This costs money, charged to your Anthropic account."
    private val autoImageHelp =
        "When this is on, the app makes pictures for some chapters of this novel. " +
            "It keeps going while you are in the app or while it is reading aloud. " +
            "That includes a novel you marked as read or one " +
            "with fewer stars than Settings asks for.\n\n" +
            "Every and Starting from chapter pick which ones. For example, every 20 " +
            "starting from chapter 0 means chapters 1, 20, 40, and so on, and " +
            "starting from chapter 1 means chapters 1, 21, 41. " +
            "Once the novel is finished, its last 5 chapters always get one too.\n\n" +
            "It waits between pictures as set in Settings, and skips a chapter that already " +
            "has one. If the next chapter is not on your phone yet, it waits. " +
            "The novels you read most recently get pictures first. " +
            "Settings can turn this on for many novels at once, or for just the novel " +
            "you are reading. This switch, when on, is only for this novel."
    private val ttsLangHelp =
        "Which language this novel is read aloud in. Auto uses the chapter's own text. Pick English, Vietnamese or Russian if that guess is wrong."
    private val recheckHelp =
        "Looks on the website to see if this novel has any new chapters."
    private val redownloadHelp =
        "Replaces this novel on your phone with a fresh download from the website. Any translations are lost, and would cost money to make again."

    init {
        find<TextView>(R.id.novelTitle).text = title
        find<Button>(R.id.recheckBtn).setOnClickListener { recheck() }
        find<Button>(R.id.redownloadBtn).setOnClickListener { confirmRedownload() }
        bindHelp(R.id.markCompleteHelp, "Complete") { markCompleteHelp }
        bindHelp(R.id.autoDownloadHelp, "Auto-download new chapters") { autoDownloadHelp }
        bindHelp(R.id.translateHelp, "Translate to English") { translateHelp }
        bindHelp(R.id.autoImageHelp, "Chapter images") { autoImageHelp }
        bindHelp(R.id.ttsLangHelp, "TTS language") { ttsLangHelp }
        bindAutoImage()
        bindHelp(R.id.recheckHelp, "Check for new chapters") { recheckHelp }
        bindHelp(R.id.redownloadHelp, "Re-download all chapters") { redownloadHelp }
    }

    /* Keep `message` in everyday words. What the reader will see, not how
       the machine does it — bindHelp is how a new string reaches the user. */
    private fun bindHelp(id: Int, title: String, message: () -> String) {
        find<View>(id).setOnClickListener {
            AlertDialog.Builder(host)
                .setTitle(title)
                .setMessage(message())
                .setPositiveButton("OK", null)
                .show()
        }
    }

    /* Reload every time the tab comes into view: a download started from
       here changes the counts, and so does one started anywhere else. */
    fun shown() {
        load()
    }

    fun hidden() {
        try { saveAutoImage() } catch (e: Exception) {}
    }

    private fun status(s: String) {
        find<TextView>(R.id.statusText).text = s
    }

    /* ---- loading ---- */

    /* `keepStatus` leaves the caller's outcome message on screen instead of
       replacing it with the summary — the messages that name a partial
       failure ("N file(s) would not delete", "the download would not start")
       were being erased by the reload that followed them. */
    private fun load(keepStatus: Boolean = false) {
        val folder = this.folder ?: return status("Pick a download folder first.")
        host.lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) { readState(folder) }
            rec = state.rec
            local = state.local
            val got = state.rec
            if (got == null) {
                status("This novel isn't in the library.")
                return@launch
            }
            if (!keepStatus) status(state.summary)
            showSiteActions(got.url)
            bindMarkComplete(folder, state)
            bindAutoDownload(folder, state)
            bindTranslate(folder, state)
            bindTtsLang(folder, state)
            find<Button>(R.id.recheckBtn).isEnabled = !busy
            find<Button>(R.id.redownloadBtn).isEnabled = !busy
        }
    }

    /* Everything the screen needs, read off the main thread in one go. */
    private class State(
        val rec: NovelRec?,
        val local: Int,
        val summary: String,
        val chapters: Int,
        val translated: Int,
        /* null when there was no chapter long enough to judge */
        val language: String?,
    )

    private fun readState(folder: String): State {
        val rec = try { store.novel(folder, slug) } catch (e: Exception) { null }
            ?: return State(null, 0, "", 0, 0, null)
        val local = NovelCheck.localCount(store, folder, rec)
        val order = try { store.getChapterOrder(folder, slug) } catch (e: Exception) { emptyMap() }
        val ch = try {
            ChapterListActivity.chapterNames(host, Uri.parse(folder), dirName, order, slug)
        } catch (e: Exception) { null }
        val ordered = ch?.ordered.orEmpty()
        val translated = ordered.count { ch?.translated?.containsKey(it) == true }
        val summary = buildString {
            if (rec.total > 0) append("$local/${rec.total} chapters") else append("$local chapter(s)")
            append(
                when {
                    ImportedBook.isImported(rec.url) -> " — added from a file"
                    rec.siteComplete -> " — the site has finished this novel"
                    rec.markedComplete -> " — you marked this novel complete"
                    else -> " — ongoing"
                },
            )
        }
        /* The language of the first chapters does not change while this
           panel is open, and measuring it reads up to five whole chapters —
           on every load, which runs after each tick and action here. "Nothing
           readable yet" (null) is not kept: the next load may find chapters. */
        val language = knownLanguage
            ?: sampleLanguage(folder, ch)?.also { knownLanguage = it }
        return State(
            rec, local, summary, ordered.size, translated, language,
        )
    }

    /* Which language this novel is actually written in, measured over a whole
       chapter of it — the same rule the reader picks a voice with.

       Measured rather than taken from the site, because the site is a weaker
       claim: it says what the site mostly publishes, not what is in this
       folder, and a novel already downloaded WITH translation has English
       chapters sitting in a Vietnamese site's directory. The site's own flag
       is the fallback for a novel with nothing readable on disk yet.

       A few chapters are tried, not one: Voices.detect wants a chapter's worth
       of letters and answers null below that, and the first chapter of a novel
       is quite often a two-line author's note. */
    private fun sampleLanguage(
        folder: String,
        ch: ChapterListActivity.Companion.Chapters?,
    ): String? {
        val treeUri = Uri.parse(folder)
        for (name in ch?.ordered.orEmpty().take(5)) {
            val ref = ch?.source?.get(name) ?: continue
            val text = try {
                if (Zips.isGzRef(ref)) Zips.readGz(host.contentResolver, treeUri, Zips.gzDocId(ref))
                else Saf.readText(host.contentResolver, treeUri, ref)
            } catch (e: Exception) { null } ?: continue
            Voices.detect(text)?.let { return it }
        }
        return null
    }

    /* ---- the two switches ---- */

    private fun bindAutoImage() {
        val autoCheck = find<CheckBox>(R.id.autoImageCheck)
        val everyInput = find<EditText>(R.id.autoImageEveryInput)
        val fromInput = find<EditText>(R.id.autoImageFromInput)
        autoCheck.isChecked = ChapterImages.autoEnabled(host, slug)
        everyInput.setText(ChapterImages.autoEvery(host, slug).toString())
        fromInput.setText(ChapterImages.autoFrom(host, slug).toString())
        /* Every / from stay editable while the box is off so the cadence
           can be set before anything is posted. */
        autoCheck.setOnCheckedChangeListener { _, checked ->
            saveAutoImage()
            if (checked) {
                val token = (prefs.getString("slackBotToken", "") ?: "").trim()
                val channel = (prefs.getString("slackChannelId", "") ?: "").trim()
                if (token.isEmpty() || channel.isEmpty()) {
                    status("Set Slack in Settings, or no images will be generated.")
                }
            }
        }
        everyInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveAutoImage()
        }
        fromInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveAutoImage()
        }
    }

    private fun saveAutoImage() {
        val everyInput = find<EditText>(R.id.autoImageEveryInput)
        val fromInput = find<EditText>(R.id.autoImageFromInput)
        val every = everyInput.text.toString().trim().toIntOrNull()?.coerceAtLeast(1)
            ?: ChapterImages.AUTO_EVERY_DEFAULT
        val from = fromInput.text.toString().trim().toIntOrNull()?.coerceAtLeast(0)
            ?: ChapterImages.AUTO_FROM_DEFAULT
        ChapterImages.setAuto(
            host, slug,
            find<CheckBox>(R.id.autoImageCheck).isChecked,
            every, from,
        )
        if (everyInput.text.toString() != every.toString()) everyInput.setText(every.toString())
        if (fromInput.text.toString() != from.toString()) fromInput.setText(from.toString())
    }

    /* Both checkbox writes run NonCancellable: lifecycleScope dies with the
       screen, and a tick followed immediately by Back was cancelled before
       the write dispatched — the setting silently not saved, showing its old
       value on the next open. */
    private fun persist(write: () -> Unit) {
        host.lifecycleScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            try { write() } catch (e: Exception) {}
        }
    }

    /* Ticked for any complete novel; untouchable when the site itself says
       finished, since only the user's own mark can be taken back. Changing
       it reloads the screen — auto-download and the summary follow it. */
    private fun bindMarkComplete(folder: String, state: State) {
        val box = find<CheckBox>(R.id.markCompleteCheck)
        val rec = state.rec ?: return
        box.setOnCheckedChangeListener(null)
        box.isChecked = rec.complete
        box.isEnabled = !rec.siteComplete
        box.alpha = if (box.isEnabled) 1f else 0.5f
        markCompleteHelp = when {
            ImportedBook.isImported(rec.url) ->
                "This book was added from a file, so the whole thing is already here."
            rec.siteComplete ->
                "The website says this novel is finished, so it is always complete."
            else -> MARK_COMPLETE_HELP
        }
        box.setOnCheckedChangeListener { _, checked ->
            host.lifecycleScope.launch {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    try {
                        store.setMarkedComplete(folder, rec.slug, rec.title.ifEmpty { title }, checked)
                    } catch (e: Exception) {}
                }
                load()
            }
        }
    }

    /* Off and untouchable when the novel is complete (the site's word or
       the user's mark) — there are no chapters left for a status check to
       find. The BOX still shows what is stored: a novel that finished after
       auto-download was turned on has not had that answer cleared, and if
       it is ever ongoing again the same tick still applies. */
    private fun bindAutoDownload(folder: String, state: State) {
        val box = find<CheckBox>(R.id.autoDownloadCheck)
        box.setOnCheckedChangeListener(null)
        box.isChecked = state.rec?.autoDownload == true
        val finished = state.rec?.complete == true
        /* Busy also greys this out (setBusy); don't fight it here. */
        box.isEnabled = !finished && !busy
        box.alpha = if (finished) 0.5f else 1f
        autoDownloadHelp = if (finished) {
            "This novel is finished, so there are no new chapters to download."
        } else {
            "Automatically download new chapters of this novel when they come out."
        }
        box.setOnCheckedChangeListener { _, checked ->
            persist { store.setAutoDownload(folder, slug, checked) }
        }
    }

    /* Translation is offered only where it would do something.

       Off and untouchable when the novel is already in English — there is
       nothing to translate — and when every chapter it has is already
       translated, where the setting would change nothing until the site adds
       more. The BOX still shows what is stored in both cases: a novel whose
       translation has caught up has not stopped being a novel the user wants
       translated, and the next chapters it gains will be. */
    private fun bindTranslate(folder: String, state: State) {
        val box = find<CheckBox>(R.id.translateCheck)
        val rec = state.rec
        box.setOnCheckedChangeListener(null)
        val appWide = prefs.getBoolean("translate", false)
        box.isChecked = rec?.translate ?: appWide
        val siteEnglish = rec?.url?.let { Sites.forUrl(it)?.english }
        /* The measurement first, the site's claim as the fallback — and
           "unknown" is not "English": a novel with no readable chapter yet on
           a Vietnamese site is one the user may well want translated. */
        val english = when {
            state.language != null -> state.language == "en"
            siteEnglish != null -> siteEnglish
            else -> false
        }
        val allTranslated = state.chapters > 0 && state.translated >= state.chapters
        /* Untouchable only when there is genuinely nothing this switch can
           ever do — an English novel. "Every chapter is translated already"
           must NOT disable it: the stored ON is what buys every chapter the
           site adds from here on, and a caught-up novel is exactly the
           moment a reader decides it costs too much. Greying the box out
           there locked them into unbounded spend with no way to say stop. */
        box.isEnabled = !english
        box.alpha = if (box.isEnabled) 1f else 0.5f
        translateHelp = when {
            english -> "This novel is already in English, so there is nothing to translate."
            allTranslated ->
                "Every chapter is already translated. New chapters will be translated " +
                    "too while this is on. This costs money, charged to your Anthropic account."
            else ->
                "Translate this novel into English. This costs money, charged to your Anthropic account."
        }
        box.setOnCheckedChangeListener { _, checked ->
            /* the one translate toggle with no key gate: ticking it with no
               key saved makes translation silently do nothing — the exact
               failure the Settings screen's save-on-pause was written to
               close. Say so; the tick still stores (it is a per-novel answer,
               not a key). */
            if (checked && (prefs.getString("apiKey", "") ?: "").isBlank()) {
                status("Set your Anthropic API key in Settings, or nothing will translate.")
            }
            persist { store.setTranslate(folder, slug, checked) }
        }
    }

    /* Auto, then each language Voices speaks. Auto is empty in the store, which is
       also what an upgrade writes — so an existing novel shows Auto and
       keeps being judged from the chapter until someone picks. */
    private fun bindTtsLang(folder: String, state: State) {
        val spinner = find<Spinner>(R.id.ttsLangSpinner)
        spinner.adapter = ArrayAdapter(
            host,
            android.R.layout.simple_spinner_dropdown_item,
            Voices.PICKER,
        )
        spinner.onItemSelectedListener = null
        var current = state.rec?.ttsLang
        spinner.setSelection(Voices.pickerPosition(current))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: android.view.View?,
                pos: Int,
                id: Long,
            ) {
                val lang = Voices.pickerLang(pos)
                if (lang == current) return
                current = lang
                persist { store.setTtsLang(folder, slug, lang) }
                onTtsLang?.invoke(lang)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    /* ---- check for new chapters ---- */

    private fun showSiteActions(url: String) {
        val show = if (ImportedBook.isImported(url)) View.GONE else View.VISIBLE
        find<View>(R.id.autoDownloadRow).visibility = show
        find<View>(R.id.recheckRow).visibility = show
        find<View>(R.id.redownloadRow).visibility =
            if (show == View.VISIBLE && allowRedownload) View.VISIBLE else View.GONE
    }

    private fun recheck() {
        val folder = this.folder ?: return
        val rec = this.rec ?: return
        if (ImportedBook.isImported(rec.url)) {
            status("This book was added from a file, so there is nothing new to check.")
            return
        }
        if (busy) return
        if (DownloadService.isBusy(Ownership.normKey(slug))) {
                    status("This novel is downloading — wait until it finishes, then check again.")
            return
        }
        setBusy(true)
        status("Checking the site…")
        host.lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                val engine = DownloadEngine(
                    host,
                    { line -> DownloadService.appendLog(line) },
                    {}, { _, _ -> },
                )
                try {
                    NovelCheck.one(engine, store, folder, rec, title, local)
                } catch (e: Exception) { null }
            }
            setBusy(false)
            if (res == null) {
                status(
                    if (NovelCheck.isChecking(slug)) {
                        "The Library's status check is on this novel right now — it does the same thing."
                    } else {
                        "Couldn't read the site's chapter list — nothing was changed."
                    },
                )
                return@launch
            }
            /* the BOX, not the snapshot the screen loaded with: ticking
               auto-download and then checking, in that order, is the obvious
               way to use this screen and the write behind the tick is
               asynchronous */
            val auto = find<CheckBox>(R.id.autoDownloadCheck).isChecked
            when {
                res.missing <= 0 -> status("Up to date — ${res.total} chapters.")
                auto -> {
                    if (NovelCheck.startDownload(host, res.url)) {
                        status("${res.missing} new chapter(s) — downloading.")
                    } else {
                        status("${res.missing} new chapter(s) — the download would not start; try again with the app open.")
                    }
                }
                else -> status("${res.missing} chapter(s) missing — turn on auto-download, or use Download in the Library.")
            }
            /* keep the outcome on screen — a reload overwrote exactly the
               messages that name a partial failure */
            load(keepStatus = true)
        }
    }

    /* ---- re-download from scratch ---- */

    private fun confirmRedownload() {
        if (busy) return
        if (ImportedBook.isImported(rec?.url.orEmpty())) return
        AlertDialog.Builder(host)
            .setTitle("Re-download this novel?")
            .setMessage(
                "Every chapter of \"$title\" will be deleted from your phone — " +
                    "including translations, which cost money and would have to be " +
                    "paid for again if translation is on. Then the whole novel is " +
                    "downloaded again from the website.",
            )
            .setPositiveButton("Delete and re-download") { _, _ -> redownload() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun redownload() {
        val folder = this.folder ?: return
        val rec = this.rec ?: return
        if (ImportedBook.isImported(rec.url)) {
            status("This book was added from a file, so there is nothing to download again.")
            return
        }
        /* the confirm dialog checks `busy` too, but it can already be on
           screen when something else sets it — the guard has to sit on the
           ACTION, or two confirmed dialogs run the wipe twice */
        if (busy) return
        if (DownloadService.isBusy(Ownership.normKey(slug))) {
            status("This novel is downloading already.")
            return
        }
        if (CompressService.runningFlow.value) {
            /* the compress pass is rewriting files in this tree; deleting
               from a snapshot while it converts leaves a fresh .gz the
               delete never saw, which the re-download then skips as already
               present — a stale chapter surviving a "delete everything" */
            status("Novels are being compressed right now — try again when that finishes.")
            return
        }
        setBusy(true)
        status("Deleting chapters…")
        host.lifecycleScope.launch {
            /* NonCancellable from the first delete to the last record write.
               This block destroys files and then repairs the records that
               describe them; cancelled between the two — Back, a rotation —
               it left the files gone and the database still claiming the
               novel complete, so the Library showed "N/N chapters" with no
               Download button over an empty folder. Once the deleting
               starts, the bookkeeping must finish. */
            val outcome = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                /* The RECORDED directory when there is one; the intent extra
                   only as a fallback. The extra was computed when the chapter
                   list opened, possibly hours ago, and for a novel whose
                   folder was never recorded it is a GUESS from the title —
                   for two novels whose titles sanitise alike, the other
                   novel's folder. */
                val recorded = try { store.dirNameFor(folder, slug) } catch (e: Exception) { null }
                val dirNow = recorded ?: dirName
                knownLanguage = null
                val wiped = deleteChapters(folder, dirNow)
                var started = false
                if (wiped.dir) {
                    /* Record the directory as this novel's BEFORE clearing
                       the index — the clear destroys the "my chapters are
                       here" evidence Ownership falls back on, and without a
                       record the re-download computed a fresh folder name and
                       built a second directory beside the emptied one.

                       ...but only on evidence: the name was already on
                       record, or nobody else claims it. A guessed name
                       another novel OWNS must not be written — recordedDir is
                       the first thing Ownership answers from, so recording
                       the guess would send every future download of this
                       novel into that novel's folder instead of stepping
                       aside. */
                    val owner = try { store.slugOwningName(folder, dirNow) } catch (e: Exception) { null }
                    if (recorded != null || owner == null ||
                        Ownership.normKey(owner) == Ownership.normKey(slug)
                    ) {
                        try { store.setDirName(folder, slug, dirNow) } catch (e: Exception) {}
                        try { store.claimFolderNameIfFree(folder, dirNow, slug) } catch (e: Exception) {}
                    }
                    /* The index describes files that are no longer there,
                       and the resume point describes a listing we are about
                       to read again from the start. Both go, so nothing
                       downstream can act on a record of a novel that has
                       just been emptied. */
                    try { store.clear(folder, slug) } catch (e: Exception) {}
                    try { store.setChapterOrder(folder, slug, emptyList()) } catch (e: Exception) {}
                    try { store.setResumePoint(folder, slug, null) } catch (e: Exception) {}
                    try { store.setDiskCount(folder, slug, 0) } catch (e: Exception) {}
                    try { store.updateNovelCheck(folder, slug, -1, false) } catch (e: Exception) {}
                    /* Start the download HERE, inside the same uncancellable
                       block. It used to run a full status check first, "for
                       an honest count" — minutes of network on a continuation
                       the activity's death silently dropped, leaving the
                       novel wiped with nothing fetching it back and no way to
                       tell. The download reads the listing itself; the count
                       arrives when it does. */
                    if (rec.url.isNotEmpty()) {
                        started = NovelCheck.startDownload(host.applicationContext, rec.url)
                    }
                }
                Pair(wiped, started)
            }
            val (wiped, started) = outcome
            setBusy(false)
            if (!wiped.dir) {
                status("Couldn't open this novel's folder — nothing was deleted.")
                return@launch
            }
            /* Say so when something survived the delete. The download will
               find those files at listed chapters' names and skip them as
               already present — the chapters of a re-download that was not
               one — and silence there is the failure worth naming. */
            val kept = if (wiped.kept > 0) " ${wiped.kept} file(s) would not delete and were left as they are." else ""
            status(
                when {
                    started -> "Deleted ${wiped.gone} file(s) — downloading again.$kept"
                    rec.url.isEmpty() ->
                        "Deleted ${wiped.gone} file(s) — no site on record for this novel; use Check status in the Library.$kept"
                    else ->
                        "Deleted ${wiped.gone} file(s) — the download would not start; use Download in the Library.$kept"
                },
            )
            load(keepStatus = true)
        }
    }

    /* How a deletion pass went. `dir` is false when the folder could not even
       be read; `kept` is the files the provider refused to remove. */
    private class Deleted(val dir: Boolean, val gone: Int, val kept: Int)

    /* Empty this novel's directory, keeping the directory itself.

       Contents rather than the folder: the directory is recorded against this
       novel and claimed in its name, and those records are what stop the next
       download building a second folder beside this one — or walking into
       another novel's. Deleting the folder and letting the download recreate
       it would put the novel wherever its title happens to compute to today,
       which for a novel that has been translated, or pushed off a colliding
       name, is somewhere else entirely.

       A refusal is REPORTED, not thrown — DocumentsContract.deleteDocument
       answers false rather than raising. Counting only the successes and
       carrying on would be the quiet failure worth avoiding here: the index is
       cleared straight after this, so a file that survived is one the download
       then finds sitting at a listed chapter's name, skips as already present,
       and leaves in place — the one chapter of a re-download that did not get
       re-downloaded, with nothing said about it. */
    private fun deleteChapters(folder: String, dirNow: String): Deleted {
        val treeUri = Uri.parse(folder)
        val dir = try {
            Saf.children(host.contentResolver, treeUri, Saf.rootId(treeUri), includeSize = false)
                .firstOrNull { it.isDir && it.name == dirNow }
        } catch (e: Exception) { null } ?: return Deleted(false, 0, 0)
        val kids = try {
            Saf.children(host.contentResolver, treeUri, dir.docId)
        } catch (e: Exception) { return Deleted(false, 0, 0) }
        var gone = 0
        var kept = 0
        for (kid in kids) {
            /* the chapters, their compressed forms, and translated/ whole —
               a partly-emptied novel is worse than either end of this */
            val isChapter = ChapterName.isStored(kid.name)
            if (!isChapter && !(kid.isDir && (kid.name == "translated" || kid.name == Scenes.DIR))) continue
            val ok = try {
                DocumentsContract.deleteDocument(
                    host.contentResolver,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, kid.docId),
                )
            } catch (e: Exception) { false }
            if (ok) gone++ else kept++
        }
        return Deleted(true, gone, kept)
    }

    private fun setBusy(b: Boolean) {
        busy = b
        find<Button>(R.id.recheckBtn).isEnabled = !b
        find<Button>(R.id.redownloadBtn).isEnabled = !b
        /* A finished novel stays untouchable even when nothing is in flight —
           setBusy used to flip this back on and undid bindAutoDownload. */
        val finished = rec?.complete == true
        find<CheckBox>(R.id.autoDownloadCheck).isEnabled = !b && !finished
    }
}
