package dev.vtlinh.noveldownloader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* Top-level list of pasted documents. Same chrome as Library: hamburger,
   title, and a single action on the right (here, new document). */
class DocumentListActivity : AppCompatActivity() {

    private val prefs by lazy { appPrefs }
    private val folderKey get() = prefs.libraryFolder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_documents)
        Nav.bindDrawer(this, Nav.Screen.DOCUMENTS)
        findViewById<Button>(R.id.addBtn).setOnClickListener { newDocument() }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun newDocument() {
        if (folderKey == null) {
            Toast.makeText(this, "Pick a download folder first — it's in Settings", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        startActivity(Intent(this, DocumentEditActivity::class.java))
    }

    private fun render() {
        val list = findViewById<LinearLayout>(R.id.documentList)
        val status = findViewById<TextView>(R.id.statusText)
        val tree = folderKey
        if (tree == null) {
            list.removeAllViews()
            status.text = "Pick a download folder first."
            return
        }
        if (!Saf.hasGrant(contentResolver, tree)) {
            list.removeAllViews()
            status.text = "The download folder is no longer available — pick it again in Settings."
            return
        }
        status.text = "Loading…"
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                try { DocumentFiles.list(this@DocumentListActivity, Uri.parse(tree)) } catch (e: Exception) { null }
            }
            list.removeAllViews()
            if (items == null) {
                status.text = "Could not read your documents. Leave this page and come back to try again."
                return@launch
            }
            if (items.isEmpty()) {
                status.text = "No documents yet. Tap + to add one."
                return@launch
            }
            status.text = "${items.size} document(s)"
            for (item in items) {
                list.addView(row(item))
            }
        }
    }

    private fun row(item: Documents.Item): TextView =
        TextView(this).apply {
            text = item.title
            textSize = 16f
            setTextColor(getColor(R.color.fg))
            setPadding(0, dp(14), 0, dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                DocumentFiles.openReader(this@DocumentListActivity, item.title, item.plainName)
            }
        }
}
