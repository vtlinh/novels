package dev.vtlinh.noveldownloader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
        try { saveKeys() } catch (e: Exception) {}
        try { saveAutoImage() } catch (e: Exception) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        findViewById<TextView>(R.id.backBtn).setOnClickListener { finish() }
        findViewById<TextView>(R.id.folderBtn).setOnClickListener { pickFolder.launch(null) }

        val key = findViewById<EditText>(R.id.apiKeyInput)
        key.setText(prefs.getString("apiKey", ""))
        key.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveKeys()
        }
        findViewById<TextView>(R.id.apiKeyLink).setOnClickListener {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://console.anthropic.com/settings/keys")),
                )
            } catch (e: Exception) {}
        }
        val slackToken = findViewById<EditText>(R.id.slackTokenInput)
        slackToken.setText(prefs.getString("slackBotToken", ""))
        slackToken.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveKeys()
        }
        val slackChannel = findViewById<EditText>(R.id.slackChannelInput)
        slackChannel.setText(prefs.getString("slackChannelId", ""))
        slackChannel.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveKeys()
        }
        findViewById<TextView>(R.id.slackLink).setOnClickListener {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://api.slack.com/apps")),
                )
            } catch (e: Exception) {}
        }
        updateFolderLabel()
        bindHelp(
            R.id.storageUsedHelp, "Used",
            "How much space your downloaded novels take up, including translations and chapter pictures.",
        )

        /* single "Compress my novels" switch: on → compress every novel and
           new downloads, off → uncompress everything and download plain. The
           background service converts the library to match either way. */
        val compressCheck = findViewById<CheckBox>(R.id.compressCheck)
        compressCheck.isChecked = Compression.enabled(this)
        compressCheck.setOnCheckedChangeListener { _, checked ->
            prefs.edit()
                .putBoolean("compressNovels", checked)
                .putBoolean("compressJobActive", true)
                .apply()
            if (prefs.getString("tree", null) == null) {
                Toast.makeText(this, "Pick a download folder first.", Toast.LENGTH_SHORT).show()
                prefs.edit().putBoolean("compressJobActive", false).apply()
            } else {
                try { CompressService.start(this) } catch (e: Exception) {}
            }
        }

        val englishOnlyCheck = findViewById<CheckBox>(R.id.englishOnlyCheck)
        englishOnlyCheck.isChecked = EnglishOnly.enabled(this)
        syncEnglishOnly()
        englishOnlyCheck.setOnCheckedChangeListener { _, checked ->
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

        val downloadAllCheck = findViewById<CheckBox>(R.id.autoDownloadAllCheck)
        downloadAllCheck.isChecked = StatusAutoCheck.downloadAll(this)
        downloadAllCheck.setOnCheckedChangeListener { _, checked ->
            StatusAutoCheck.setDownloadAll(this, checked)
        }

        /* keep the reader's screen on while TTS reads aloud (off by default) */
        val keepAwakeCheck = findViewById<CheckBox>(R.id.keepAwakeCheck)
        keepAwakeCheck.isChecked = prefs.getBoolean("keepAwake", false)
        keepAwakeCheck.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("keepAwake", checked).apply()
        }

        val hideForeignCheck = findViewById<CheckBox>(R.id.hideForeignCheck)
        hideForeignCheck.isChecked =
            prefs.getBoolean(ForeignLetters.HIDE_KEY, ForeignLetters.HIDE_DEFAULT)
        hideForeignCheck.setOnCheckedChangeListener { _, checked ->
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
        findViewById<View>(R.id.apiKeyCard).visibility = if (on) View.GONE else View.VISIBLE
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
        val autoCheck = findViewById<CheckBox>(R.id.autoImageCheck)
        val readingCheck = findViewById<CheckBox>(R.id.autoImageReadingCheck)
        val everyInput = findViewById<EditText>(R.id.autoImageEveryInput)
        val gapInput = findViewById<EditText>(R.id.autoImageGapInput)
        val fromInput = findViewById<EditText>(R.id.autoImageFromInput)
        val starsInput = findViewById<EditText>(R.id.autoImageMinStarsInput)
        val unreadCheck = findViewById<CheckBox>(R.id.autoImageUnreadCheck)
        autoCheck.isChecked = ChapterImages.globalEnabled(this)
        readingCheck.isChecked = ChapterImages.readingOnly(this)
        everyInput.setText(ChapterImages.globalEvery(this).toString())
        gapInput.setText(ChapterImages.globalGapMinutes(this).toString())
        fromInput.setText(ChapterImages.globalFrom(this).toString())
        starsInput.setText(ChapterImages.minStars(this).toString())
        unreadCheck.isChecked = ChapterImages.unreadOnly(this)
        syncAutoImageMode()
        autoCheck.setOnCheckedChangeListener { _, _ ->
            saveAutoImage()
        }
        readingCheck.setOnCheckedChangeListener { _, _ ->
            syncAutoImageMode()
            saveAutoImage()
        }
        unreadCheck.setOnCheckedChangeListener { _, _ -> saveAutoImage() }
        val persist = { _: android.view.View, hasFocus: Boolean ->
            if (!hasFocus) saveAutoImage()
        }
        everyInput.setOnFocusChangeListener(persist)
        gapInput.setOnFocusChangeListener(persist)
        fromInput.setOnFocusChangeListener(persist)
        starsInput.setOnFocusChangeListener(persist)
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
        val everyInput = findViewById<EditText>(R.id.autoImageEveryInput)
        val gapInput = findViewById<EditText>(R.id.autoImageGapInput)
        val fromInput = findViewById<EditText>(R.id.autoImageFromInput)
        val starsInput = findViewById<EditText>(R.id.autoImageMinStarsInput)
        val every = everyInput.text.toString().trim().toIntOrNull()?.coerceAtLeast(1)
            ?: ChapterImages.AUTO_EVERY_DEFAULT
        val gap = ChapterImages.clampGapMinutes(
            gapInput.text.toString().trim().toIntOrNull()
                ?: ChapterImages.AUTO_GAP_MINUTES_DEFAULT,
        )
        val from = fromInput.text.toString().trim().toIntOrNull()?.coerceAtLeast(0)
            ?: ChapterImages.AUTO_FROM_DEFAULT
        val stars = starsInput.text.toString().trim().toIntOrNull()
            ?.coerceIn(0, NovelRating.MAX)
            ?: ChapterImages.AUTO_MIN_STARS_DEFAULT
        ChapterImages.setGlobal(
            this,
            findViewById<CheckBox>(R.id.autoImageCheck).isChecked,
            every, from, stars,
            findViewById<CheckBox>(R.id.autoImageUnreadCheck).isChecked,
            findViewById<CheckBox>(R.id.autoImageReadingCheck).isChecked,
            gap,
        )
        if (everyInput.text.toString() != every.toString()) everyInput.setText(every.toString())
        if (gapInput.text.toString() != gap.toString()) gapInput.setText(gap.toString())
        if (fromInput.text.toString() != from.toString()) fromInput.setText(from.toString())
        if (starsInput.text.toString() != stars.toString()) starsInput.setText(stars.toString())
    }

    /* Keep `message` in everyday words. What the reader will see, not how
       the machine does it — bindHelp is how a new string reaches the user. */
    private fun bindHelp(id: Int, title: String, message: String) {
        findViewById<View>(id).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun saveKeys() {
        prefs.edit()
            .putString("apiKey", findViewById<EditText>(R.id.apiKeyInput).text.toString().trim())
            .putString("slackBotToken", findViewById<EditText>(R.id.slackTokenInput).text.toString().trim())
            .putString("slackChannelId", findViewById<EditText>(R.id.slackChannelInput).text.toString().trim())
            .apply()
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
