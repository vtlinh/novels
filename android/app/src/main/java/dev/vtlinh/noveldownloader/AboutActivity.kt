package dev.vtlinh.noveldownloader

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* About: app description, author, source, and the update control. Version
   opens the release notes in a dialog — the notes themselves are not
   inline. Nothing on this page installs on its own — the button downloads a
   newer build and then turns into "Install". That mirrors the notification the background check posts. */
class AboutActivity : AppCompatActivity() {

    private val btn by lazy { findViewById<Button>(R.id.checkUpdateBtn) }
    private val status by lazy { findViewById<TextView>(R.id.updateStatus) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        findViewById<TextView>(R.id.backBtn).setOnClickListener { finish() }

        if (EnglishOnly.enabled(this)) {
            findViewById<TextView>(R.id.aboutText).text =
                "A personal novel reader and downloader. It downloads chapters from the " +
                    "websites and can read them aloud — all offline once downloaded."
        }

        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) { "?" }
        findViewById<TextView>(R.id.aboutVersion).text = versionName
        bindReleaseNotes(versionName)

        findViewById<TextView>(R.id.aboutRepo).setOnClickListener {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/vtlinh/novels")),
                )
            } catch (e: Exception) {}
        }

        btn.setOnClickListener {
            /* an already-downloaded build turns this into the Install tap */
            val pending = Updater.pendingUpdateName(this)
            if (pending != null) {
                UpdateLog.add(this, "Install tapped on the About page.")
                installPending(pending)
            } else {
                checkForUpdate()
            }
        }

        /* Not on a rebuild, nor when reopened from Recents: both carry the
           old tap's intent, and nobody tapped Install this time. */
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromRecents &&
            intent.action == Updater.ACTION_INSTALL_UPDATE
        ) {
            UpdateLog.add(this, "Install tapped on the notification.")
            Updater.holdAutoCheck()
            Updater.cancelUpdateNotification(this)
            installOnResume = true
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Updater.installStatus.collect { if (it != null) showInstallStatus() }
            }
        }
    }

    /* the Install tap on the notification, carried out once this page is on
       screen so the system's confirmation can open over it */
    private var installOnResume = false

    private fun showInstallStatus() {
        showPendingIfAny()
        Updater.installStatus.value?.let { status.text = it }
    }

    /* reflect whatever the background check left on disk */
    private fun showPendingIfAny(): Boolean {
        val pending = Updater.pendingUpdateName(this) ?: run {
            btn.text = "Check for updates"
            return false
        }
        btn.text = "Install v$pending"
        status.text = "v$pending is downloaded and ready to install."
        return true
    }

    private fun checkForUpdate() {
        btn.isEnabled = false
        Updater.setInstallStatus(null)
        status.text = "Checking…"
        lifecycleScope.launch {
            val latest = Updater.latestVersion()
            if (latest == null) {
                status.text = "Couldn't reach the update server — check your connection."
                btn.isEnabled = true
                return@launch
            }
            if (latest.first <= Updater.currentVersionCode(this@AboutActivity)) {
                status.text = "You're on the latest version (v${latest.second})."
                btn.isEnabled = true
                return@launch
            }
            status.text = "Downloading v${latest.second}…"
            val apk = Updater.ensureApk(this@AboutActivity, latest.first)
            btn.isEnabled = true
            if (apk == null) {
                status.text = "Update download failed — try again."
                return@launch
            }
            /* downloaded, not installed: the button becomes Install */
            Updater.rememberPendingName(this@AboutActivity, latest.second)
            if (!showPendingIfAny()) status.text = "Update download failed — try again."
        }
    }

    private fun installPending(versionName: String) {
        /* the OS blocks installs unless "Install unknown apps" is granted to
           this app — send the user to the toggle */
        if (!Updater.canInstall(this)) {
            UpdateLog.add(this, "Novels isn't allowed to install apps yet, opening that setting.")
            status.text = "Allow Novels to install updates in the screen that opens, " +
                "then tap Install again."
            Updater.openInstallPermission(this)
            return
        }
        Updater.cancelUpdateNotification(this)
        /* A healthy install kills this process within seconds. Still being
           here after that means the session stalled, and another tap abandons
           it and re-commits the cached APK (no re-download). Say it can take
           a moment, because a tap too soon abandons an install that was
           going through. */
        Updater.setInstallStatus(
            "Installing v$versionName… The app closes when it's done. " +
                "If nothing happens after a minute, tap Install again.",
        )
        /* committing streams the whole APK into the install session — tens of
           megabytes of copying, far too slow for the main thread */
        lifecycleScope.launch {
            val why = withContext(Dispatchers.IO) { Updater.installPending(applicationContext) }
            if (why != null) {
                UpdateLog.add(applicationContext, why)
                Updater.setInstallStatus(why)
            }
        }
    }

    /* Version is the tap target. The notes live in a dialog so the About
       page stays a short card; every version still has its own header. */
    private fun bindReleaseNotes(versionName: String) {
        val tsv = try {
            assets.open("changelog.tsv").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            return
        }
        val sections = ReleaseNotes.sections(tsv, versionName)
        if (sections.isEmpty()) return
        val notes = formatReleaseNotes(sections)
        val open = View.OnClickListener {
            val pad = (20 * resources.displayMetrics.density).toInt()
            val body = TextView(this).apply {
                text = notes
                textSize = 14f
                setLineSpacing(0f, 1.25f)
                setPadding(pad, pad / 2, pad, pad / 2)
            }
            val scroll = ScrollView(this).apply { addView(body) }
            AlertDialog.Builder(this)
                .setTitle("Release Notes")
                .setView(scroll)
                .setPositiveButton("OK", null)
                .show()
        }
        findViewById<TextView>(R.id.aboutVersionLabel).setOnClickListener(open)
        findViewById<TextView>(R.id.aboutVersion).setOnClickListener(open)
    }

    private fun formatReleaseNotes(sections: List<ReleaseNotes.Section>): CharSequence {
        val fg = ContextCompat.getColor(this, R.color.fg)
        val muted = ContextCompat.getColor(this, R.color.muted)
        val sb = SpannableStringBuilder()
        for ((i, sec) in sections.withIndex()) {
            if (i > 0) sb.append("\n\n")
            val start = sb.length
            sb.append(sec.version)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(fg), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append('\n')
            for ((j, line) in sec.summaries.withIndex()) {
                if (j > 0) sb.append('\n')
                val bulletAt = sb.length
                sb.append("• ").append(line)
                sb.setSpan(
                    ForegroundColorSpan(muted),
                    bulletAt,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        return sb
    }

    /* How the last install went is old news once the page is closed. */
    override fun onDestroy() {
        if (isFinishing) Updater.setInstallStatus(null)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        /* Coming back from the system's confirmation says nothing about the
           answer: it closes on Install as well as on Cancel. InstallReceiver
           reports how it went. */
        showInstallStatus()
        if (installOnResume) {
            installOnResume = false
            val pending = Updater.pendingUpdateName(this)
            /* the download can be cleared from the cache between the notice
               and the tap: fetch it again */
            if (pending != null) installPending(pending) else checkForUpdate()
        }
    }
}
