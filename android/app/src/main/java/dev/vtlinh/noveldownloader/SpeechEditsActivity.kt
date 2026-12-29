package dev.vtlinh.noveldownloader

import android.app.Dialog
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/* Manage the TTS "speech edits" — regex find/replace rules applied before a
   sentence is spoken. A User tab (fully editable, reorderable) and a Default
   tab (built-in rules; editable via per-rule overrides, with ⟲ restoring a
   rule to its hard-coded form), plus a full-page add/edit form. The search
   box narrows the list to the rules that match what you type. */
class SpeechEditsActivity : AppCompatActivity() {

    companion object {
        /* the novel the page was opened from; with it, a rule can be changed
           for that novel only */
        const val EXTRA_SLUG = "slug"
    }

    private var slug: String? = null
    /* this novel's own versions, by rule id (empty without a novel) */
    private var novelEdits: Map<String, SpeechEdit> = emptyMap()

    private var tab = 0            // 0 = User, 1 = Default
    /* selected rows within the current tab (multi-select). Kept ascending so
       "move to top/bottom" preserves the items' on-screen order. Typed as the
       SortedSet interface so both sortedSetOf(...) and Range.toSortedSet()
       assign cleanly. */
    private var selected: java.util.SortedSet<Int> = sortedSetOf()
    private var userList = mutableListOf<SpeechEdit>()

    /* the rows shown right now: (index in the FULL current list, edit) — the
       full-list index keeps move/delete/restore addressing the right items
       while the hide-inactive filter or a search is hiding rows */
    private val visible = ArrayList<Pair<Int, SpeechEdit>>()
    private lateinit var listView: android.widget.ListView
    private var listAdapter: android.widget.BaseAdapter? = null
    private lateinit var emptyMsg: TextView
    private lateinit var footer: TextView
    private lateinit var userTab: TextView
    private lateinit var defaultTab: TextView
    private lateinit var toolbar: LinearLayout
    private lateinit var userOnlyBtns: List<View>   // +, ↑, ↓, ✕ (User tab)
    private lateinit var restoreBtn: View           // ⟲ (Default tab)
    private var ovrIds: Set<String> = emptySet()    // overridden default ids
    /* ⋮ menu toggle: list only the enabled edits (persisted) */
    private var hideInactive = false
    /* what the search box currently says; not saved — leaving the screen
       and coming back starts from the full list */
    private var searchQuery = ""
    private lateinit var searchField: EditText
    private lateinit var searchClear: TextView
    /* long-press enters multi-select; taps then toggle rows. Outside it, a
       tap opens the row in the editor. Deselecting the last row exits. */
    private var multiSelect = false

    /* @Voice-format import/export via the Storage Access Framework */
    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri -> uri?.let { doExport(it) } }
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { confirmImport(it) } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun doExport(uri: Uri) {
        /* the file format has no way to say which novel a rule is for */
        val global = userList.filter { it.novel == null }
        try {
            contentResolver.openOutputStream(uri)?.use {
                it.write(SpeechEdits.export(global).toByteArray())
            }
            Toast.makeText(this, "Exported ${global.size} edits", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmImport(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't read file: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        val parsed = SpeechEdits.parse(text)
        if (parsed.isEmpty()) {
            Toast.makeText(this, "No rules found in that file", Toast.LENGTH_LONG).show()
            return
        }
        val kept = userList.filter { it.novel != null }
        AlertDialog.Builder(this)
            .setTitle("Import speech edits")
            .setMessage("Replace your ${userList.size - kept.size} user edit(s) with ${parsed.size} imported edit(s)?")
            .setPositiveButton("Replace") { _, _ ->
                userList = (parsed + kept).toMutableList()
                SpeechEdits.saveUser(this, userList)
                selected = sortedSetOf()
                switchTab(0)
                Toast.makeText(this, "Imported ${parsed.size} edits", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userList = SpeechEdits.user(this)
        slug = intent.getStringExtra(EXTRA_SLUG)?.takeIf { it.isNotEmpty() }
        hideInactive = getSharedPreferences("app", MODE_PRIVATE)
            .getBoolean("hideInactiveEdits", false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
        }
        /* A focusable parent would swallow the first tap. This zero-size
           view takes the initial focus instead, so opening the screen does
           not put the cursor in the search box and raise the keyboard. */
        val focusSink = View(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(0, 0)
        }
        root.addView(focusSink)

        /* header */
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.card))
        }
        header.addView(
            TextView(this).apply {
                text = "←"; textSize = 20f; setTextColor(getColor(R.color.fg))
                setPadding(dp(14), dp(12), dp(10), dp(12))
                isClickable = true; isFocusable = true
                setOnClickListener { finish() }
            },
        )
        header.addView(
            TextView(this).apply {
                text = "Speech edits"; textSize = 18f
                setTextColor(getColor(R.color.fg)); setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        /* ⋮ context menu: import/export live behind it to keep the header clean */
        val menuBtn = TextView(this).apply {
            text = "⋮"; textSize = 20f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.fg))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isClickable = true; isFocusable = true
        }
        menuBtn.setOnClickListener {
            val menu = android.widget.PopupMenu(this, menuBtn)
            menu.menu.add("Import")
            menu.menu.add("Export")
            menu.menu.add("Hide inactive").apply {
                isCheckable = true
                isChecked = hideInactive
            }
            menu.setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "Import" -> importLauncher.launch(arrayOf("*/*"))
                    "Export" -> exportLauncher.launch("replaceeng.txt")
                    "Hide inactive" -> {
                        hideInactive = !hideInactive
                        getSharedPreferences("app", MODE_PRIVATE).edit()
                            .putBoolean("hideInactiveEdits", hideInactive).apply()
                        multiSelect = false          // hidden rows must not stay selected
                        selected = sortedSetOf()
                        refresh()
                    }
                }
                true
            }
            menu.show()
        }
        header.addView(menuBtn)
        root.addView(header)

        /* User / Default tabs */
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(getColor(R.color.card))
        }
        fun tabView(label: String) = TextView(this).apply {
            text = label; textSize = 15f; gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            isClickable = true; isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        userTab = tabView("User").apply { setOnClickListener { switchTab(0) } }
        defaultTab = tabView("Default").apply { setOnClickListener { switchTab(1) } }
        tabs.addView(userTab)
        tabs.addView(defaultTab)
        root.addView(tabs)

        /* The default list is long, and a rule is only its pattern and what
           it says, so finding one is a search rather than a scroll. */
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.card))
            setPadding(dp(12), dp(4), dp(4), dp(8))
        }
        searchField = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_input)
            setPadding(dp(11), dp(8), dp(11), dp(8))
            setTextColor(getColor(R.color.fg))
            setHintTextColor(getColor(R.color.muted))
            textSize = 14f
            hint = "Search edits"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    v.clearFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(v.windowToken, 0)
                    true
                } else {
                    false
                }
            }
        }
        searchClear = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(getColor(R.color.muted))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "Clear search"
            setOnClickListener { searchField.setText("") }
        }
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                refresh()
            }
        })
        searchRow.addView(searchField)
        searchRow.addView(searchClear)
        root.addView(searchRow)

        /* toolbar: User tab gets add / edit / up / down / delete; the Default
           tab gets edit / restore (defaults are editable, ⟲ reverts one back
           to its built-in form) */
        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(getColor(R.color.btn_secondary))
        }
        fun toolBtn(glyph: String, onTap: () -> Unit) = TextView(this).apply {
            text = glyph; textSize = 20f; gravity = Gravity.CENTER
            setTextColor(getColor(R.color.fg)); setPadding(0, dp(10), 0, dp(10))
            isClickable = true; isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onTap() }
        }
        val addBtn = toolBtn("+") { openEditor(null) }
        toolbar.addView(addBtn)
        /* no edit button: tapping a row (outside multi-select) opens it */
        /* short press nudges one step; long press moves all selected to the
           very top (↑) or very bottom (↓) after a confirm dialog */
        val upBtn = toolBtn("↑") { moveSelected(-1) }
        upBtn.setOnLongClickListener { confirmMoveToEdge(true); true }
        toolbar.addView(upBtn)
        val downBtn = toolBtn("↓") { moveSelected(1) }
        downBtn.setOnLongClickListener { confirmMoveToEdge(false); true }
        toolbar.addView(downBtn)
        val delBtn = toolBtn("✕") { deleteSelected() }
        toolbar.addView(delBtn)
        restoreBtn = toolBtn("⟲") { confirmRestoreSelected() }
        toolbar.addView(restoreBtn)
        userOnlyBtns = listOf(addBtn, upBtn, downBtn, delBtn)
        root.addView(toolbar)

        /* fast-scrollable list (a real ListView so the fast-scroll thumb
           works, like the reader's chapter drawer) */
        val listWrap = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        listAdapter = object : android.widget.BaseAdapter() {
            override fun getCount() = visible.size
            override fun getItem(pos: Int) = visible[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val (idx, edit) = visible[pos]
                return rowView(idx, edit)
            }
        }
        listView = android.widget.ListView(this).apply {
            divider = null
            isFastScrollEnabled = true
            isFastScrollAlwaysVisible = true
            adapter = listAdapter
        }
        emptyMsg = TextView(this).apply {
            setTextColor(getColor(R.color.muted)); textSize = 14f
            setPadding(dp(16), dp(24), dp(16), dp(24)); gravity = Gravity.CENTER
            visibility = View.GONE
        }
        listWrap.addView(listView)
        listWrap.addView(
            emptyMsg,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        root.addView(listWrap)

        /* footer count */
        footer = TextView(this).apply {
            textSize = 12f; setTextColor(getColor(R.color.muted))
            setBackgroundColor(getColor(R.color.card))
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        root.addView(footer)

        setContentView(root)
        focusSink.requestFocus()
        switchTab(0)
    }

    private fun globalList(): List<SpeechEdit> =
        if (tab == 0) userList else SpeechEdits.effectiveDefaults(this)

    /* same rows, same order as globalList(), with this novel's versions in
       their slots — indices address both */
    private fun currentList(): List<SpeechEdit> = SpeechEdits.forNovel(globalList(), novelEdits)

    private fun switchTab(t: Int) {
        tab = t
        multiSelect = false
        selected = sortedSetOf()
        val on = getColor(R.color.fg)
        val off = getColor(R.color.muted)
        userTab.setTextColor(if (t == 0) on else off)
        defaultTab.setTextColor(if (t == 1) on else off)
        userTab.setTypeface(null, if (t == 0) Typeface.BOLD else Typeface.NORMAL)
        defaultTab.setTypeface(null, if (t == 1) Typeface.BOLD else Typeface.NORMAL)
        userOnlyBtns.forEach { it.visibility = if (t == 0) View.VISIBLE else View.GONE }
        restoreBtn.visibility = if (t == 1) View.VISIBLE else View.GONE
        refresh()
    }

    private fun refresh() {
        ovrIds = if (tab == 1) SpeechEdits.overrides(this).keys else emptySet()
        novelEdits = SpeechEdits.novelEdits(this, slug)
        val listed = SpeechEdits.visibleRows(
            currentList(), slug, novelEdits.keys, hideInactive, searchQuery,
        )
        /* a row the filters hid must not stay selected — ✕/⟲ would act on
           a rule the list isn't showing */
        selected = SpeechEdits.selectionOnScreen(selected, listed.rows)
        if (selected.isEmpty()) multiSelect = false
        visible.clear()
        visible.addAll(listed.rows)
        listAdapter?.notifyDataSetChanged()
        val empty = SpeechEdits.emptyText(tab == 0, listed, searchQuery)
        if (empty == null) {
            emptyMsg.visibility = View.GONE
        } else {
            emptyMsg.text = empty
            emptyMsg.visibility = View.VISIBLE
        }
        searchClear.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
        footer.text = SpeechEdits.footer(listed, selected.size, searchQuery)
    }

    /* changed for, or added for, the novel the page was opened from */
    private fun isForNovel(edit: SpeechEdit) = edit.id in novelEdits || edit.novel != null

    private fun rowView(index: Int, edit: SpeechEdit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(8), dp(12), dp(8))
            setBackgroundColor(
                when {
                    index in selected -> 0x334F8CFF
                    isForNovel(edit) -> 0x227EE2A8
                    else -> 0x00000000
                },
            )
        }
        val check = CheckBox(this).apply {
            isChecked = edit.enabled
            setOnClickListener {
                val s = slug
                if (s != null && edit.id in novelEdits) {
                    SpeechEdits.saveNovelEdit(
                        this@SpeechEditsActivity, s, edit.copy(enabled = isChecked),
                    )
                } else if (tab == 0) {
                    userList[index].enabled = isChecked
                    SpeechEdits.saveUser(this@SpeechEditsActivity, userList)
                } else {
                    /* a default's on/off state is stored as an override;
                       ⟲ restore brings back the built-in (enabled) form */
                    SpeechEdits.saveOverride(
                        this@SpeechEditsActivity, edit.copy(enabled = isChecked),
                    )
                }
                refresh()
            }
        }
        row.addView(check)

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        /* titles are gone from the UI — a rule IS its pattern/replacement */
        val line1 = edit.pattern
        val line2 = edit.replace
        texts.addView(
            TextView(this).apply {
                text = line1; textSize = 15f
                setTextColor(if (edit.enabled) getColor(R.color.fg) else getColor(R.color.muted))
                if (!edit.enabled) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
            },
        )
        if (line2.isNotEmpty()) {
            texts.addView(
                TextView(this).apply {
                    text = line2; textSize = 13f; setTextColor(getColor(R.color.muted))
                    if (!edit.enabled) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                },
            )
        }
        if (edit.id in ovrIds) {
            texts.addView(
                TextView(this).apply {
                    text = "modified — select and tap ⟲ to restore the built-in"
                    textSize = 11f; setTextColor(getColor(R.color.accent))
                },
            )
        }
        row.addView(texts)

        row.isClickable = true
        row.setOnClickListener {
            if (multiSelect) {
                /* in multi-select a tap toggles the row; dropping the last
                   selected row leaves multi-select mode */
                if (index in selected) selected.remove(index) else selected.add(index)
                if (selected.isEmpty()) multiSelect = false
                refresh()
            } else {
                /* normal mode: tap opens the row in the editor */
                val list = currentList()
                if (index in list.indices) openEditor(list[index], forDefault = tab == 1)
            }
        }
        /* long-press enters multi-select mode with this row selected */
        row.setOnLongClickListener {
            multiSelect = true
            selected.add(index)
            refresh()
            true
        }
        return row
    }

    /* ⟲ (Default tab): confirm, then drop the overrides of every selected
       default, reverting each to its hard-coded built-in form */
    private fun confirmRestoreSelected() {
        if (tab != 1) return
        val list = currentList()
        val ids = selected.mapNotNull { list.getOrNull(it)?.id }.filter { it in ovrIds }
        if (ids.isEmpty()) {
            Toast.makeText(this, "Select modified default edit(s) to restore", Toast.LENGTH_SHORT).show()
            return
        }
        val what = if (ids.size == 1) "this edit" else "these ${ids.size} edits"
        AlertDialog.Builder(this)
            .setTitle("Restore default")
            .setMessage("Restore $what back to the built-in default?")
            .setPositiveButton("Restore") { _, _ ->
                ids.forEach { SpeechEdits.clearOverride(this, it) }
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /* single-step nudge — one selected row at a time (the bulk move is the
       long-press "to top/bottom") */
    private fun moveSelected(delta: Int) {
        if (tab != 0) return
        if (selected.size != 1) {
            Toast.makeText(
                this,
                if (selected.isEmpty()) "Long-press an edit to select it first"
                else "Long-press ↑/↓ to move all selected to the top/bottom",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val from = selected.first()
        /* step past rows that aren't listed, or the press looks like it did nothing */
        val pos = visible.indexOfFirst { it.first == from }
        val to = visible.getOrNull(pos + delta)?.first ?: return
        val item = userList.removeAt(from)
        userList.add(to, item)
        selected = sortedSetOf(to)
        SpeechEdits.saveUser(this, userList)
        refresh()
    }

    /* confirm, then move every selected edit to the top (or bottom), keeping
       their relative order */
    private fun confirmMoveToEdge(top: Boolean) {
        if (tab != 0 || selected.isEmpty()) {
            Toast.makeText(this, "Long-press an edit to select it first", Toast.LENGTH_SHORT).show()
            return
        }
        val n = selected.size
        val where = if (top) "top" else "bottom"
        val what = if (n == 1) "this edit" else "these $n edits"
        AlertDialog.Builder(this)
            .setTitle("Move to $where")
            .setMessage("Move $what to the $where of the list?")
            .setPositiveButton("Move") { _, _ -> moveSelectedToEdge(top) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun moveSelectedToEdge(top: Boolean) {
        if (tab != 0 || selected.isEmpty()) return
        val idxs = selected.toList()              // ascending → on-screen order
        val items = idxs.map { userList[it] }
        for (i in idxs.sortedDescending()) userList.removeAt(i)
        if (top) {
            userList.addAll(0, items)
            selected = (0 until items.size).toSortedSet()
        } else {
            val base = userList.size
            userList.addAll(items)
            selected = (base until base + items.size).toSortedSet()
        }
        SpeechEdits.saveUser(this, userList)
        refresh()
    }

    private fun deleteSelected() {
        if (tab != 0 || selected.isEmpty()) return
        for (i in selected.toList().sortedDescending()) {
            if (i in userList.indices) userList.removeAt(i)
        }
        multiSelect = false
        selected = sortedSetOf()
        SpeechEdits.saveUser(this, userList)
        refresh()
    }

    private fun addUser(edit: SpeechEdit, top: Boolean) {
        if (top) {
            userList.add(0, edit)
            selected = selected.map { it + 1 }.toSortedSet()
        } else {
            userList.add(edit)
        }
        SpeechEdits.saveUser(this, userList)
    }

    private fun moveUserToTop(id: String) {
        val idx = userList.indexOfFirst { it.id == id }
        if (idx <= 0) return
        userList.add(0, userList.removeAt(idx))
        selected = selected.map { if (it == idx) 0 else if (it < idx) it + 1 else it }.toSortedSet()
        SpeechEdits.saveUser(this, userList)
    }

    /* full-page add/edit form; forDefault saves the result as an override of
       the built-in default instead of into the user list. `shown` is the row
       as listed, which may be this novel's version of the rule. */
    private fun openEditor(shown: SpeechEdit?, forDefault: Boolean = false) {
        val novelSlug = slug
        val existing = shown?.let { e -> globalList().firstOrNull { it.id == e.id } ?: e }
        val novelVersion = shown?.let { novelEdits[it.id] }
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val scroll = ScrollView(this).apply { setBackgroundColor(getColor(R.color.bg)) }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        scroll.addView(form)

        fun label(t: String) = TextView(this).apply {
            text = t; textSize = 13f; setTextColor(getColor(R.color.muted))
            setPadding(0, dp(14), 0, dp(4))
        }
        fun field(value: String, hintText: String) = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_input)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            setTextColor(getColor(R.color.fg)); setHintTextColor(getColor(R.color.muted))
            textSize = 14f; hint = hintText
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(value)
        }

        form.addView(
            TextView(this).apply {
                text = if (existing == null) "Add speech edit" else "Edit speech edit"
                textSize = 20f; setTextColor(getColor(R.color.fg)); setTypeface(null, Typeface.BOLD)
            },
        )

        val onlyNovel = CheckBox(this).apply {
            text = "Only for this novel"; textSize = 14f; setTextColor(getColor(R.color.fg))
            setPadding(dp(6), dp(12), 0, 0)
            isChecked = novelVersion != null || existing?.novel != null
        }

        val start = novelVersion ?: existing
        form.addView(label("Type"))
        val typeSpinner = Spinner(this)
        typeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Case Insensitive", "Case Sensitive", "Regular Expression"),
        )
        typeSpinner.setSelection(start?.type ?: 2)
        form.addView(typeSpinner)

        val wholeWord = CheckBox(this).apply {
            text = "Match whole words only"; textSize = 14f; setTextColor(getColor(R.color.fg))
            setPadding(dp(6), dp(12), 0, dp(4))
            isChecked = start?.wholeWord ?: false
        }
        form.addView(wholeWord)

        form.addView(label("Pattern"))
        val patternField = field(SpeechEdits.typedPattern(start?.pattern ?: ""), "text or regex to match")
        form.addView(patternField)

        form.addView(label("Replace"))
        val replaceField = field(start?.replace ?: "", "replacement text")
        form.addView(replaceField)

        /* default rules keep their built-in order */
        val atTop = CheckBox(this).apply {
            text = "Put at the top"; textSize = 14f; setTextColor(getColor(R.color.fg))
            setPadding(dp(6), dp(12), 0, 0)
        }
        if (!forDefault) form.addView(atTop)
        if (novelSlug != null) form.addView(onlyNovel)

        fun load(e: SpeechEdit) {
            typeSpinner.setSelection(e.type)
            wholeWord.isChecked = e.wholeWord
            patternField.setText(SpeechEdits.typedPattern(e.pattern))
            replaceField.setText(e.replace)
        }
        /* off: the fields show the rule all novels use, so saving without
           touching them leaves it as it was; back on: this novel's version */
        onlyNovel.setOnCheckedChangeListener { _, on ->
            /* a rule added for this novel has no other version to show */
            if (existing?.novel != null) return@setOnCheckedChangeListener
            val e = if (on) novelVersion else existing
            if (e != null) load(e)
        }

        /* live test — the text box starts as the paragraph TTS last stopped
           at (falling back to a sample sentence); it stays freely editable */
        form.addView(label("Test"))
        val SAMPLE = "There is a tinge of annoyance on Azure Dragon's face."
        val ttsPara = getSharedPreferences("app", MODE_PRIVATE)
            .getString("lastTtsPara", null)?.takeIf { it.isNotBlank() }
        val applyAll = CheckBox(this).apply {
            text = "Apply all active edits"
            textSize = 14f; setTextColor(getColor(R.color.fg))
            setPadding(dp(6), 0, 0, dp(4))
        }
        form.addView(applyAll)
        val testInput = field(ttsPara ?: SAMPLE, "text to test against")
        form.addView(testInput)
        val testResult = TextView(this).apply {
            textSize = 14f; setTextColor(getColor(R.color.accent)); setPadding(0, dp(10), 0, 0)
        }
        form.addView(testResult)

        fun previewEdit(): SpeechEdit = SpeechEdit(
            id = existing?.id ?: "preview",
            title = existing?.title ?: "",   // titles no longer edited; keep as-is
            type = typeSpinner.selectedItemPosition,
            wholeWord = wholeWord.isChecked,
            pattern = SpeechEdits.typedPattern(patternField.text.toString()),
            replace = replaceField.text.toString(),
            enabled = true,
            isDefault = false,
        )
        /* every active rule in speaking order — user rules then defaults,
           with this novel's versions — with the form's in-progress version
           substituted for the rule being edited (first with "Put at the top",
           after the user rules when adding a new one) */
        fun allActiveRules(cur: Pair<Regex, String>): List<Pair<Regex, String>> {
            val out = ArrayList<Pair<Regex, String>>()
            val top = !forDefault && atTop.isChecked
            if (top) out.add(cur)
            for (e in SpeechEdits.forNovel(userList, novelEdits)) {
                if (!e.appliesTo(novelSlug)) continue
                if (!forDefault && existing != null && e.id == existing.id) { if (!top) out.add(cur) }
                else if (e.enabled) e.compiled()?.let { out.add(it) }
            }
            if (existing == null && !top) out.add(cur)
            for (e in SpeechEdits.forNovel(SpeechEdits.effectiveDefaults(this), novelEdits)) {
                if (forDefault && existing != null && e.id == existing.id) out.add(cur)
                else if (e.enabled) e.compiled()?.let { out.add(it) }
            }
            return out
        }
        fun updateTest() {
            val edit = previewEdit()
            val compiled = edit.compiled()
            testResult.setTextColor(getColor(if (compiled == null) R.color.err else R.color.accent))
            if (compiled == null) {
                testResult.text = "Invalid pattern"
                return
            }
            /* This runs on every keystroke while a pattern is being TYPED, so
               it sees every half-finished nested quantifier on the way to a
               real rule — against a real paragraph, which is the worst case
               for backtracking. On the main thread that is a frozen editor
               and an ANR, and a catch cannot help because a hang is not an
               exception. Off-thread with a budget: a rule that doesn't come
               back says so instead. */
            val input = testInput.text.toString()
            val rules = if (applyAll.isChecked) allActiveRules(compiled) else listOf(compiled)
            val fold = getSharedPreferences("app", MODE_PRIVATE)
                .getBoolean(SpeechText.FOLD_ALL_CAPS_KEY, SpeechText.FOLD_ALL_CAPS_DEFAULT)
            val done = SpeechEdits.within(300L) {
                try {
                    SpeechText.apply(rules, input, fold)
                } catch (e: Exception) {
                    "Invalid pattern"
                }
            }
            if (done == null) testResult.setTextColor(getColor(R.color.err))
            testResult.text = done ?: "This pattern is too slow to run"
        }
        applyAll.setOnCheckedChangeListener { _, _ -> updateTest() }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { updateTest() }
        }
        patternField.addTextChangedListener(watcher)
        replaceField.addTextChangedListener(watcher)
        testInput.addTextChangedListener(watcher)
        wholeWord.setOnCheckedChangeListener { _, _ -> updateTest() }
        atTop.setOnCheckedChangeListener { _, _ -> updateTest() }
        typeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = updateTest()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        updateTest()

        /* CANCEL / SAVE */
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(20), 0, 0)
        }
        fun bigBtn(t: String) = TextView(this).apply {
            text = t; textSize = 15f; gravity = Gravity.CENTER
            setTextColor(getColor(R.color.fg)); setTypeface(null, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_input)
            setPadding(0, dp(14), 0, dp(14))
            isClickable = true; isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancel = bigBtn("CANCEL").apply { setOnClickListener { dialog.dismiss() } }
        val save = bigBtn("SAVE").apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(12)
            setTextColor(getColor(R.color.accent))
            setOnClickListener {
                val edit = previewEdit()
                if (edit.pattern.isEmpty()) {
                    patternField.error = "Pattern is required"; return@setOnClickListener
                }
                if (edit.compiled() == null) {
                    patternField.error = "Invalid regex"; return@setOnClickListener
                }
                val ctx = this@SpeechEditsActivity
                val top = !forDefault && atTop.isChecked
                fun done() {
                    if (top && existing != null) moveUserToTop(existing.id)
                    dialog.dismiss()
                    refresh()
                    if (top) listView.setSelection(0)
                }
                if (novelSlug != null && onlyNovel.isChecked) {
                    when {
                        existing == null ->
                            addUser(edit.copy(id = SpeechEdits.newId(), novel = novelSlug), top)
                        existing.novel != null -> {
                            val idx = userList.indexOfFirst { it.id == existing.id }
                            if (idx >= 0) {
                                userList[idx] = edit.copy(enabled = userList[idx].enabled, novel = novelSlug)
                            }
                            SpeechEdits.saveUser(ctx, userList)
                        }
                        else -> SpeechEdits.saveNovelEdit(
                            ctx, novelSlug, edit.copy(id = existing.id, enabled = novelVersion?.enabled ?: true),
                        )
                    }
                    done()
                    return@setOnClickListener
                }
                if (novelSlug != null && existing != null && novelVersion != null) {
                    SpeechEdits.clearNovelEdit(ctx, novelSlug, existing.id)
                }
                /* a rule added for this novel, box now off, is saved below
                   without its novel — it becomes a rule for all novels */
                val unchanged = existing != null && existing.novel == null && edit.type == existing.type &&
                    edit.wholeWord == existing.wholeWord && edit.pattern == existing.pattern &&
                    edit.replace == existing.replace
                if (unchanged) {
                    /* nothing to store — and saving an untouched default would
                       mark it modified */
                } else if (forDefault && existing != null) {
                    /* an edited default is stored as an override in its slot */
                    SpeechEdits.saveOverride(
                        ctx,
                        edit.copy(id = existing.id, enabled = existing.enabled, isDefault = true),
                    )
                } else if (existing == null) {
                    addUser(edit.copy(id = SpeechEdits.newId()), top)
                } else {
                    val idx = userList.indexOfFirst { it.id == existing.id }
                    if (idx >= 0) userList[idx] = edit.copy(enabled = userList[idx].enabled)
                    SpeechEdits.saveUser(ctx, userList)
                }
                done()
            }
        }
        btnRow.addView(cancel)
        btnRow.addView(save)
        form.addView(btnRow)

        SystemBars.keepClear(scroll)
        dialog.setContentView(scroll)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        )
        dialog.show()
    }
}
