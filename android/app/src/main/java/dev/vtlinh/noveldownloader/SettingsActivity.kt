package dev.vtlinh.noveldownloader

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* App settings: the Storage card (download folder, library size, and
   "Compress my novels"), English only, the Anthropic API key and Slack bot token,
   library-wide chapter pictures, library auto status-check interval,
   and reading options. Toggling compression starts a background pass
   that converts every novel to match; new downloads follow the same
   flag. The keys are saved on focus loss and when leaving.
   Descriptions live behind each setting's help icon. */
class SettingsActivity : AppCompatActivity() {

    private companion object {
        /* the secrets typed here, by the preference each is kept in */
        val KEY_FIELDS = listOf(
            "apiKey" to R.id.apiKeyInput,
            "slackBotToken" to R.id.slackTokenInput,
            "slackChannelId" to R.id.slackChannelInput,
        )
    }

    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    /* bumped on every scan so a slower walk cannot overwrite a newer folder */
    private var storageGen = 0

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri != null) {
                Saf.adoptTree(this, uri)
                updateFolderLabel()
                refreshStorage()
            }
        }

    /* Android does not deliver onFocusChange(false) when the screen is torn
       down, so the focus-loss save alone lost the key whenever it was typed
       and Back was pressed — and a missing key makes translation silently do
       nothing, with no error anywhere to explain it. */
    override fun onPause() {
        super.onPause()
        saveKeys()
        saveAutoImage()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        findViewById<TextView>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<TextView>(R.id.folderBtn).setOnClickListener { pickFolder.launch(null) }

        for ((pref, id) in KEY_FIELDS) {
            findViewById<EditText>(id).apply {
                setText(prefs.getString(pref, ""))
                onLeft { saveKeys() }
            }
        }
        findViewById<TextView>(R.id.apiKeyLink).setOnClickListener { openLink(ANTHROPIC_KEYS_URL) }
        findViewById<TextView>(R.id.slackLink).setOnClickListener { openLink("https://api.slack.com/apps") }
        updateFolderLabel()
        bindHelp(
            R.id.storageUsedHelp, "Used",
            "How much space your downloaded novels take up, including translations and chapter pictures.",
        )

        /* single "Compress my novels" switch: on → compress every novel and
           new downloads, off → uncompress everything and download plain. The
           background service converts the library to match either way. */
        bindCheck(R.id.compressCheck, Compression.enabled(this)) { checked ->
            val hasFolder = prefs.getString("tree", null) != null
            prefs.edit()
                .putBoolean("compressNovels", checked)
                .putBoolean("compressJobActive", hasFolder)
                .apply()
            if (hasFolder) {
                try { CompressService.start(this) } catch (e: Exception) {}
            } else {
                Toast.makeText(this, "Pick a download folder first.", Toast.LENGTH_SHORT).show()
            }
        }

        syncEnglishOnly()
        bindCheck(R.id.englishOnlyCheck, EnglishOnly.enabled(this)) { checked ->
            EnglishOnly.set(this, checked)
            syncEnglishOnly()
        }

        /* Automatic library status check: 0 = never, 1..7 = minimum days
           between foreground sweeps (StatusAutoCheck, same lifecycle as the
           self-updater). */
        val daysLabel = findViewById<TextView>(R.id.statusCheckDaysLabel)
        val daysSeek = findViewById<SeekBar>(R.id.statusCheckDaysSeek)
        fun daysCaption(d: Int) = when (d) {
            0 -> "Never"
            1 -> "1 day"
            else -> "$d days"
        }
        val initialDays = StatusAutoCheck.days(this)
        daysSeek.max = 7
        daysSeek.progress = initialDays
        daysLabel.text = daysCaption(initialDays)
        daysSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                daysLabel.text = daysCaption(progress)
                if (fromUser) StatusAutoCheck.setDays(this@SettingsActivity, progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        bindCheck(R.id.autoDownloadAllCheck, StatusAutoCheck.downloadAll(this)) { checked ->
            StatusAutoCheck.setDownloadAll(this, checked)
        }

        /* keep the reader's screen on while TTS reads aloud (off by default) */
        bindCheck(R.id.keepAwakeCheck, prefs.getBoolean("keepAwake", false)) { checked ->
            prefs.edit().putBoolean("keepAwake", checked).apply()
        }

        bindCheck(
            R.id.hideForeignCheck,
            prefs.getBoolean(ForeignLetters.HIDE_KEY, ForeignLetters.HIDE_DEFAULT),
        ) { checked ->
            prefs.edit().putBoolean(ForeignLetters.HIDE_KEY, checked).apply()
        }

        bindHelp(
            R.id.compressHelp, "Compress my novels",
            "Makes your downloaded novels and documents smaller so they take up less space. You can still read them as usual.",
        )
        bindHelp(
            R.id.englishOnlyHelp, "English only",
            "Hides translation, and the Vietnamese websites on the Browse page. " +
                "Nothing is translated while this is on, even a novel you set to translate.\n\n" +
                "Vietnamese novels can still be downloaded, read, and read aloud. " +
                "Translations you already have are kept, and those novels open in English.",
        )
        bindHelp(
            R.id.apiKeyHelp, "Anthropic API key",
            "Lets the app translate chapters into English. Translation costs money, charged to your Anthropic account.",
        )
        bindHelp(
            R.id.slackHelp, "Slack",
            "The app uses Slack to make chapter pictures. Generate image asks for a " +
                "picture of the chapter you are reading and saves it. Poll image checks " +
                "whether that picture is ready yet.\n\n" +
                "1. Create an app at api.slack.com/apps\n" +
                "2. Give it permission to send and read files, and to join and read " +
                "channels: files:write, files:read, channels:join, " +
                "channels:history, groups:history\n" +
                "3. Install the app and copy the bot token (it starts with xoxb-)\n" +
                "4. Invite the bot to your channel\n" +
                "5. Channel ID is the C… in the channel's Slack link",
        )
        bindHelp(
            R.id.statusCheckHelp, "Automatic status check",
            "How often the app looks for new chapters in your novels.",
        )
        bindHelp(
            R.id.keepAwakeHelp, "Keep screen awake",
            "Keeps the screen on while the app is reading aloud.",
        )
        bindHelp(
            R.id.hideForeignHelp, "Dim other languages",
            "Chinese, Korean, Russian and other foreign writing is shown faintly and " +
                "not read aloud, in every novel. Accented letters like é, numbers, punctuation and " +
                "emojis stay. A chapter written mostly in another language is shown and " +
                "read as usual. Your files do not change.",
        )
        bindAutoImage()
    }

    /* What Settings says about translation, gone while English only is on.
       The saved key stays where it is. */
    private fun syncEnglishOnly() {
        val on = EnglishOnly.enabled(this)
        findViewById<View>(R.id.apiKeyCard).isVisible = !on
        bindHelp(
            R.id.autoDownloadAllHelp, "Download new chapters of every novel",
            "When the app checks for new chapters, it also downloads every chapter " +
                "your novels are missing, each novel as soon as it has been checked.\n\n" +
                "When this is off, only novels with their own auto-download turned on " +
                "are downloaded." +
                if (on) "" else " Novels you set to translate are translated as they " +
                    "download, which costs money.",
        )
    }

    private fun bindAutoImage() {
        for ((id, value) in listOf(
            R.id.autoImageEveryInput to ChapterImages.globalEvery(this),
            R.id.autoImageGapInput to ChapterImages.globalGapMinutes(this),
            R.id.autoImageFromInput to ChapterImages.globalFrom(this),
            R.id.autoImageMinStarsInput to ChapterImages.minStars(this),
        )) {
            findViewById<EditText>(id).apply {
                setText(value.toString())
                onLeft { saveAutoImage() }
            }
        }
        bindCheck(R.id.autoImageCheck, ChapterImages.globalEnabled(this)) { saveAutoImage() }
        bindCheck(R.id.autoImageUnreadCheck, ChapterImages.unreadOnly(this)) { saveAutoImage() }
        bindCheck(R.id.autoImageReadingCheck, ChapterImages.readingOnly(this)) {
            syncAutoImageMode()
            saveAutoImage()
        }
        syncAutoImageMode()
        bindHelp(
            R.id.autoImageHelp, "Chapter images",
            "Auto-generate images makes pictures for novels that meet the filters below. " +
                "Auto-generate for the novel I'm reading makes pictures for the novel " +
                "open in the reader. After you leave the reader, it keeps going for the " +
                "novel you last read aloud. While Auto-generate for the novel I'm reading " +
                "is on, that novel is the one these settings follow. Pictures keep going " +
                "while you are in the app or while it is reading aloud.\n\n" +
                "Every and Starting from chapter pick which chapters. For example, " +
                "every 20 starting from chapter 0 means chapters 1, 20, 40, and so on. " +
                "A finished novel also always gets pictures for its last 5 chapters. " +
                "Wait minutes between pictures is how long the app waits " +
                "after asking for one before asking for the next. " +
                "At least N stars skips novels with fewer stars — your own rating, " +
                "or the website's rating until you rate a novel yourself. " +
                "Only unread novels skips ones you marked as read.\n\n" +
                "A novel with Auto-generate images on in its own settings " +
                "is always included, even if you marked it as read or it has fewer stars.",
        )
    }

    /* The reading option is the one these settings follow while it is
       on. The library switch and its filters stay as they were, ready
       for when the reading option is turned off. */
    private fun syncAutoImageMode() {
        val reading = findViewById<CheckBox>(R.id.autoImageReadingCheck).isChecked
        findViewById<CheckBox>(R.id.autoImageCheck).isEnabled = !reading
        findViewById<EditText>(R.id.autoImageMinStarsInput).isEnabled = !reading
        findViewById<CheckBox>(R.id.autoImageUnreadCheck).isEnabled = !reading
    }

    private fun saveAutoImage() {
        fun number(id: Int, default: Int, range: IntRange) =
            findViewById<EditText>(id).settleNumber(default, range)
        fun ticked(id: Int) = findViewById<CheckBox>(id).isChecked
        ChapterImages.setGlobal(
            this,
            enabled = ticked(R.id.autoImageCheck),
            every = number(R.id.autoImageEveryInput, ChapterImages.AUTO_EVERY_DEFAULT, 1..Int.MAX_VALUE),
            from = number(R.id.autoImageFromInput, ChapterImages.AUTO_FROM_DEFAULT, 0..Int.MAX_VALUE),
            minStars = number(
                R.id.autoImageMinStarsInput, ChapterImages.AUTO_MIN_STARS_DEFAULT, 0..NovelRating.MAX,
            ),
            unreadOnly = ticked(R.id.autoImageUnreadCheck),
            readingOnly = ticked(R.id.autoImageReadingCheck),
            gapMinutes = number(
                R.id.autoImageGapInput, ChapterImages.AUTO_GAP_MINUTES_DEFAULT,
                ChapterImages.AUTO_GAP_MINUTES_MIN..ChapterImages.AUTO_GAP_MINUTES_MAX,
            ),
        )
    }

    private fun bindHelp(id: Int, title: String, message: String) =
        findViewById<View>(id).showsHelp(title) { message }

    private fun bindCheck(id: Int, on: Boolean, changed: (Boolean) -> Unit) {
        findViewById<CheckBox>(id).apply {
            isChecked = on
            setOnCheckedChangeListener { _, checked -> changed(checked) }
        }
    }

    private fun saveKeys() {
        val edit = prefs.edit()
        for ((pref, id) in KEY_FIELDS) {
            edit.putString(pref, findViewById<EditText>(id).text.toString().trim())
        }
        edit.apply()
    }

    override fun onResume() {
        super.onResume()
        refreshStorage()
    }

    private fun updateFolderLabel() {
        val tree = prefs.getString("tree", null)
        findViewById<TextView>(R.id.folderLabel).text =
            if (tree == null) "No folder selected"
            else folderDisplayName(tree)
    }

    /* Off the main thread. Per-novel sizes live in the DB; a matching
       folder stamp skips the SAF walk. Forgotten sizes, or a stamp that
       no longer matches (a file arrived or left, including from outside
       the app), are remeasured. */
    private fun refreshStorage() {
        val gen = ++storageGen
        val label = findViewById<TextView>(R.id.storageUsedLabel)
        val tree = prefs.getString("tree", null)
        if (tree == null) {
            label.text = "—"
            return
        }
        val preview = try {
            val known = DownloadStore.of(this).diskCaches(tree).map { it.bytes }.filter { it >= 0L }
            if (known.isEmpty()) null else Storage.format(known.sum())
        } catch (e: Exception) { null }
        if (label.text.isNullOrBlank() || label.text == "—" || label.text == "…") {
            label.text = preview ?: "…"
        }
        lifecycleScope.launch {
            val text = try {
                withContext(Dispatchers.IO) {
                    measure(tree, gen) { partial ->
                        val shown = Storage.label(partial)
                        runOnUiThread {
                            if (gen == storageGen && !isDestroyed) label.text = shown
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                return@launch
            } catch (e: Exception) {
                preview ?: "—"
            }
            if (text == null || gen != storageGen) return@launch
            label.text = text
        }
    }

    private fun measure(tree: String, gen: Int, onPartial: (Storage.Total) -> Unit): String? {
        val treeUri = Uri.parse(tree)
        val store = DownloadStore.of(this)
        val caches = try { store.diskCaches(tree) } catch (e: Exception) { emptyList() }
        val root = Saf.children(
            contentResolver, treeUri, Saf.rootId(treeUri), includeSize = false,
        )
        val byName = HashMap<String, Saf.Entry>()
        for (e in root) if (e.isDir) byName[e.name] = e
        fun kids(docId: String) = try {
            Saf.children(contentResolver, treeUri, docId).map {
                Folder.Item(it.name, it.docId, it.isDir, it.size)
            }
        } catch (e: Exception) {
            emptyList()
        }
        var acc = Storage.Total(0L, 0, 0)
        for (row in caches) {
            if (gen != storageGen || isDestroyed) return null
            val dir = byName[row.dirName] ?: continue
            val dirMod = Saf.modified(contentResolver, treeUri, dir.docId)
            val trId = row.stamp?.trId ?: ""
            val trMod = if (trId.isEmpty()) 0L else Saf.modified(contentResolver, treeUri, trId)
            val now = Folder.Stamp(dir.docId, dirMod, trId, trMod)
            val hit = Storage.remembered(row.bytes, row.stamp, now)
            if (hit != null) {
                acc += Storage.Total(hit, if (hit == 0L) 0 else 1, 0)
                onPartial(acc)
                continue
            }
            /* mtime BEFORE the listing, same race Folder.Stamp documents */
            val listing = kids(dir.docId)
            val translated = listing.firstOrNull { it.isDir && it.name == "translated" }
            val trNow = translated?.let { Saf.modified(contentResolver, treeUri, it.ref) } ?: 0L
            val stamp = Folder.Stamp(dir.docId, dirMod, translated?.ref ?: "", trNow)
            var got = Storage.of(listing)
            if (translated != null) got += Storage.of(kids(translated.ref))
            val scenes = listing.firstOrNull { it.isDir && it.name == Scenes.DIR }
            if (scenes != null) got += Storage.ofScenes(kids(scenes.ref))
            acc += got
            if (got.files == 0 || got.files != got.unknown) {
                try { store.setDiskBytes(tree, row.slug, got.bytes, stamp) } catch (e: Exception) {}
            }
            onPartial(acc)
        }
        return Storage.label(acc)
    }

    /* "primary:Documents/Novels" -> "Novels" */
    private fun folderDisplayName(tree: String): String {
        val seg = Uri.parse(tree).lastPathSegment ?: return tree
        return seg.substringAfterLast(':').substringAfterLast('/').ifEmpty { seg }
    }
}
