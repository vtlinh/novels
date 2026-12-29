package dev.vtlinh.noveldownloader

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* App update, download, status-check, and Slack image lines. The library no longer
   prints them inline — open this screen from the drawer. */
class LogsActivity : AppCompatActivity() {

    companion object {
        /* lines the view may hold between full rebuilds */
        private const val MAX_SHOWN = 800
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logs)
        findViewById<TextView>(R.id.backBtn).setOnClickListener { finish() }

        val text = findViewById<TextView>(R.id.logsText)
        val scroll = findViewById<ScrollView>(R.id.logsScroll)
        val status = findViewById<TextView>(R.id.logsStatus)
        val stop = findViewById<Button>(R.id.logsStopBtn)

        stop.setOnClickListener {
            stop.text = "Stopping…"
            startService(
                Intent(this, DownloadService::class.java)
                    .setAction(DownloadService.ACTION_STOP),
            )
        }

        /* A busy download logs several lines a second, and rebuilding the
           whole 400-line text for each one re-laid-out all of it. Only the
           new lines are appended; the view is rebuilt when the feed was
           cleared or replaced, and once it has grown to MAX_SHOWN lines —
           the feed drops its head at 400, appending never does. */
        var rendered: List<String> = emptyList()
        var shownLines = 0
        fun render(lines: List<String>) {
            val k = LogTail.added(rendered, lines)
            if (rendered.isEmpty() || lines.isEmpty() || k < 0 || shownLines + k > MAX_SHOWN) {
                text.text = if (lines.isEmpty()) {
                    "Nothing logged yet."
                } else {
                    lines.joinToString("\n")
                }
                shownLines = lines.size
            } else if (k > 0) {
                text.append(lines.takeLast(k).joinToString("\n", prefix = "\n"))
                shownLines += k
            }
            rendered = lines
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }

        val updates = findViewById<TextView>(R.id.logsUpdates)
        lifecycleScope.launch {
            val lines = withContext(Dispatchers.IO) { UpdateLog.read(applicationContext) }
            if (lines.isNotEmpty()) {
                updates.text = "App updates\n$lines\n"
                updates.visibility = View.VISIBLE
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        render(DownloadService.logFlow.value)
        status.text = DownloadService.statusFlow.value
        stop.visibility =
            if (DownloadService.runningFlow.value) View.VISIBLE else View.GONE

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadService.logFlow.collectLatest { render(it) }
                }
                launch {
                    DownloadService.statusFlow.collectLatest { status.text = it }
                }
                launch {
                    DownloadService.runningFlow.collectLatest { running ->
                        stop.visibility = if (running) View.VISIBLE else View.GONE
                        if (running) stop.text = "Stop"
                    }
                }
            }
        }
    }
}
