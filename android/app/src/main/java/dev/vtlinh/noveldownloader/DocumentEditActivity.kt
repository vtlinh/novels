package dev.vtlinh.noveldownloader

import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/* New or existing document. X discards; Save writes under the pasted-text
   folder (gzipped when that setting is on) and opens reading mode. */
class DocumentEditActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }

    private lateinit var titleView: TextView
    private lateinit var body: EditText

    private var defaultTitle: String = ""
    private var replacing: String? = null
    private val isNew get() = replacing == null
    private var currentTitle: String = ""
    private var saving = false
    private var bodyReady = false

    /* what is typed, kept across a rebuild of this screen */
    private lateinit var draft: File
    private lateinit var saveBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_document_edit)
        titleView = findViewById(R.id.docTitle)
        body = findViewById(R.id.docBody)
        saveBtn = findViewById(R.id.saveBtn)

        replacing = intent.getStringExtra(Documents.EXTRA_FILE)
        defaultTitle = savedInstanceState?.getString(STATE_DEFAULT)
            ?: Documents.defaultTitle(
                SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
            )
        currentTitle = savedInstanceState?.getString(STATE_TITLE)
            ?: intent.getStringExtra("title")
            ?: if (isNew) defaultTitle else (replacing?.let { Documents.stemOf(it) } ?: Documents.UNTITLED)
        titleView.text = currentTitle

        findViewById<TextView>(R.id.closeBtn).setOnClickListener { finish() }
        titleView.setOnClickListener { showTitleDialog { applyTitle(it) } }
        saveBtn.setOnClickListener { onSaveClicked() }

        /* The view must not keep the text itself: it goes in the state Android
           hands back, and a long story there closes the app. */
        body.isSaveEnabled = false
        draft = File(cacheDir, savedInstanceState?.getString(STATE_DRAFT) ?: "draft-${UUID.randomUUID()}")

        /* Coming back after a rebuild must not skip the read: the editor
           starts empty, and Save of that empty string would replace the
           file. The draft is there only when the previous instance had
           actually loaded the document. */
        val typed = if (savedInstanceState == null) null else readDraft()
        if (typed != null || isNew) {
            body.setText(typed.orEmpty())
            body.setSelection((savedInstanceState?.getInt(STATE_CURSOR) ?: 0).coerceIn(0, body.length()))
            bodyReady = true
        } else {
            saveBtn.isEnabled = false
            loadExisting()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TITLE, currentTitle)
        outState.putString(STATE_DEFAULT, defaultTitle)
        outState.putInt(STATE_CURSOR, body.selectionStart)
        if (bodyReady && writeDraft()) outState.putString(STATE_DRAFT, draft.name)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) draft.delete()
    }

    private fun readDraft(): String? = try { draft.readText() } catch (e: IOException) { null }

    private fun writeDraft(): Boolean = try {
        draft.writeText(body.text.toString())
        true
    } catch (e: IOException) { false }

    private fun applyTitle(title: String) {
        currentTitle = title
        titleView.text = title
    }

    private fun loadExisting() {
        val tree = prefs.getString("tree", null) ?: return
        val file = replacing ?: return
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                try { DocumentFiles.read(this@DocumentEditActivity, Uri.parse(tree), file) } catch (e: Exception) { null }
            }
            if (isFinishing) return@launch
            if (text == null) {
                Toast.makeText(this@DocumentEditActivity, "Could not read that document", Toast.LENGTH_LONG).show()
                return@launch
            }
            /* Keystrokes into the empty editor while it was loading are not
               the document. */
            body.setText(text)
            bodyReady = true
            saveBtn.isEnabled = true
        }
    }

    private fun onSaveClicked() {
        /* A new document still wearing the date stamp has not been named yet
           — ask before writing, so the folder is not full of Document 2026-08-20. */
        if (isNew && currentTitle == defaultTitle) {
            showTitleDialog { applyTitle(it); save() }
            return
        }
        save()
    }

    private fun save() {
        /* An existing document still being read has an empty editor, and
           saving that would replace the only copy. */
        if (saving || !bodyReady) return
        val tree = prefs.getString("tree", null)
        if (tree == null) {
            Toast.makeText(this, "Pick a download folder first — it's in Settings", Toast.LENGTH_LONG).show()
            return
        }
        saving = true
        saveBtn.isEnabled = false
        val title = Documents.displayTitle(currentTitle)
        applyTitle(title)
        val text = body.text?.toString() ?: ""
        val was = replacing
        lifecycleScope.launch {
            val written = withContext(Dispatchers.IO) {
                try {
                    DocumentFiles.write(this@DocumentEditActivity, Uri.parse(tree), title, text, was)
                } catch (e: Exception) { null }
            }
            if (written == null) {
                saving = false
                saveBtn.isEnabled = true
                Toast.makeText(this@DocumentEditActivity, "Could not save that document", Toast.LENGTH_LONG).show()
                return@launch
            }
            DocumentFiles.openReader(
                this@DocumentEditActivity,
                Documents.stemOf(written) ?: title,
                written,
                replaced = was,
            )
            finish()
        }
    }

    private fun showTitleDialog(onSave: (String) -> Unit) {
        val pad = dp(22)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, dp(4))
        }
        val input = EditText(this).apply {
            setText(currentTitle)
            setSelection(text.length)
            setTextColor(getColor(R.color.fg))
            setHintTextColor(getColor(R.color.muted))
            hint = "Title"
            background = getDrawable(R.drawable.bg_input)
            val p = dp(11)
            setPadding(p, p, p, p)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        }
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle("Document title")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                onSave(Documents.displayTitle(input.text?.toString() ?: ""))
            }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val STATE_TITLE = "title"
        private const val STATE_DEFAULT = "defaultTitle"
        private const val STATE_DRAFT = "draft"
        private const val STATE_CURSOR = "cursor"
    }
}
