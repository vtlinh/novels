package dev.vtlinh.noveldownloader

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* Cover, title, author and description of a book added from the phone. Many
   PDFs carry none of them, and there is no site to read them from. X
   discards; Save writes all of it, and RESULT_OK says it was tried. Only the library
   record and the cover file change: the book's folder keeps its name, so
   its chapters and the reading spot stay where they are. */
class BookEditActivity : AppCompatActivity() {

    private lateinit var titleInput: EditText
    private lateinit var authorInput: EditText
    private lateinit var descriptionInput: EditText
    private lateinit var chooseCoverBtn: Button
    private lateinit var saveBtn: Button

    private var slug = ""
    private var folder = ""
    private var book: NovelRec? = null

    /* the picture picked but not saved yet, and what it decoded to */
    private var pickedUri: Uri? = null
    private var picked: Bitmap? = null
    private var busyWithCover = false
    private var saving = false

    private val pickCover =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            when {
                uri == null -> {}
                contentResolver.getType(uri) == PDF -> readPdf(uri)
                else -> showPicked(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_book_edit)
        titleInput = findViewById(R.id.bookTitle)
        authorInput = findViewById(R.id.bookAuthor)
        descriptionInput = findViewById(R.id.bookDescription)
        saveBtn = findViewById(R.id.saveBtn)
        findViewById<View>(R.id.coverWrap).clipToOutline = true
        findViewById<View>(R.id.closeBtn).setOnClickListener { finish() }
        chooseCoverBtn = findViewById(R.id.chooseCoverBtn)
        chooseCoverBtn.setOnClickListener { pickCover.launch(arrayOf("image/*", PDF)) }
        saveBtn.setOnClickListener { save() }

        slug = intent.getStringExtra(EXTRA_SLUG) ?: return finish()
        folder = getSharedPreferences("app", MODE_PRIVATE).getString("tree", null) ?: return finish()
        refreshButtons()
        /* The fields restore themselves after a rebuild, but only text that
           was really loaded may stand in for the stored record: saving an
           editor that never filled would blank the description. */
        load(fill = savedInstanceState?.getBoolean(STATE_LOADED) != true)
        savedInstanceState?.getString(STATE_COVER)?.let { showPicked(Uri.parse(it)) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LOADED, book != null)
        pickedUri?.let { outState.putString(STATE_COVER, it.toString()) }
    }

    private fun load(fill: Boolean) {
        titleInput.isEnabled = false
        authorInput.isEnabled = false
        descriptionInput.isEnabled = false
        lifecycleScope.launch {
            val (rec, cover) = withContext(Dispatchers.IO) {
                val rec = try {
                    DownloadStore.of(this@BookEditActivity).novel(folder, slug)
                } catch (e: Exception) { null }
                rec to Covers.thumb(this@BookEditActivity, slug)
            }
            if (rec == null || !ImportedBook.addedFromPhone(rec.url)) {
                toast("Could not open that book's details")
                finish()
                return@launch
            }
            if (fill) {
                titleInput.setText(ImportedBook.shownTitle(rec.title, rec.author))
                authorInput.setText(rec.author)
                descriptionInput.setText(rec.description)
            }
            titleInput.isEnabled = true
            authorInput.isEnabled = true
            descriptionInput.isEnabled = true
            book = rec
            showPicks()
            if (picked == null && cover != null) showCover(cover)
            refreshButtons()
        }
    }

    private fun showPicked(uri: Uri) {
        busyWithCover = true
        refreshButtons()
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { Covers.decodePicked(this@BookEditActivity, uri) }
            busyWithCover = false
            if (bmp == null) {
                toast("Could not open that picture")
            } else {
                pickedUri = uri
                picked = bmp
                showCover(bmp)
            }
            refreshButtons()
        }
    }

    /* A PDF chosen here fills the row to choose from — the way in for a book
       added before the app kept its pictures. */
    private fun readPdf(uri: Uri) {
        busyWithCover = true
        refreshButtons()
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { BookImport.readCapped(it) }
                        ?.let { CoverPicks.saveFromPdf(this@BookEditActivity, slug, it) } ?: false
                } catch (e: Exception) { false }
            }
            busyWithCover = false
            refreshButtons()
            if (found) showPicks() else toast("Could not find any pictures in that PDF")
        }
    }

    /* The PDF's pages and pictures; for a book without them, the pictures
       saved with its chapters. */
    private suspend fun showPicks() {
        val picks = withContext(Dispatchers.IO) {
            CoverPicks.list(this@BookEditActivity, slug).ifEmpty {
                val dirName = DownloadStore.of(this@BookEditActivity).dirNameFor(folder, slug).orEmpty()
                ChapterImages.listSaved(this@BookEditActivity, folder, dirName, slug).map { it.uri }
            }
        }
        val visibility = if (picks.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.picksLabel).visibility = visibility
        findViewById<RecyclerView>(R.id.picksList).apply {
            this.visibility = visibility
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            adapter = PicksAdapter(picks)
        }
    }

    private class PickHolder(val image: ImageView) : RecyclerView.ViewHolder(image) {
        var decode: Job? = null
    }

    /* Decoded as they scroll into view: an illustrated book has hundreds. */
    private inner class PicksAdapter(private val picks: List<Uri>) : RecyclerView.Adapter<PickHolder>() {

        override fun getItemCount() = picks.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = PickHolder(
            ImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(dp(84), dp(112)).apply { marginEnd = dp(8) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundResource(R.drawable.bg_cover)
                clipToOutline = true
            },
        )

        override fun onBindViewHolder(holder: PickHolder, position: Int) {
            val uri = picks[position]
            holder.image.setImageDrawable(null)
            holder.image.contentDescription = "Picture ${position + 1} of ${picks.size}"
            holder.image.setOnClickListener { if (!busyWithCover && !saving) showPicked(uri) }
            holder.decode?.cancel()
            holder.decode = lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    ChapterImages.thumb(this@BookEditActivity, uri, dp(84))
                }
                holder.image.setImageBitmap(bmp)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showCover(bmp: Bitmap) {
        findViewById<ImageView>(R.id.coverImage).setImageBitmap(bmp)
        findViewById<TextView>(R.id.noCover).visibility = View.GONE
    }

    private fun save() {
        val rec = book ?: return
        if (busyWithCover || saving) return
        val author = ImportedBook.cleanAuthor(authorInput.text.toString())
        val title = ImportedBook.shownTitle(titleInput.text.toString(), author)
        if (title.isEmpty()) {
            toast("Give the book a title first")
            return
        }
        val description = descriptionInput.text.toString().trim()
        val cover = picked
        saving = true
        /* now, not at the end: leaving mid-save does not undo it, and the
           book page has to look again either way */
        setResult(RESULT_OK)
        refreshButtons()
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                (cover == null || BookCoverFetch.fromUser(this@BookEditActivity, rec.slug, cover)) && try {
                    DownloadStore.of(this@BookEditActivity)
                        .setBookDetails(folder, rec.slug, title, author, description)
                    true
                } catch (e: Exception) { false }
            }
            if (!saved) {
                saving = false
                refreshButtons()
                toast("Could not save the changes. Try again.")
                return@launch
            }
            /* a better title or author may find the cover the old could not */
            if (title != rec.title || author != rec.author) BookCoverFetch.allowRetry(this@BookEditActivity, rec.slug)
            finish()
        }
    }

    private fun refreshButtons() {
        chooseCoverBtn.isEnabled = !busyWithCover && !saving
        saveBtn.isEnabled = book != null && !busyWithCover && !saving
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_SLUG = "slug"
        private const val PDF = "application/pdf"
        private const val STATE_LOADED = "loaded"
        private const val STATE_COVER = "cover"
    }
}
