package dev.vtlinh.noveldownloader

import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isInvisible
import androidx.core.view.isVisible

/* The full-page reading settings: a header, a tab bar at the top, one tab
   per settings page. Reading is always there; Novel is there whenever the
   page is about a novel (not a document). */
object SettingsPage {

    const val TAB_READING = 0
    const val TAB_NOVEL = 1

    private class Tab(val cell: Int, val label: Int, val line: Int, val page: Int)

    private val TABS = listOf(
        Tab(R.id.readingTab, R.id.readingTabLabel, R.id.readingTabLine, R.id.readingPage),
        Tab(R.id.novelTab, R.id.novelTabLabel, R.id.novelTabLine, R.id.novelPage),
    )

    /* `slug` null or empty → Reading only. `reader` is the reader the page
       is opened from, or null from the chapter list. `setUpNovel` lets the
       caller wire the Novel tab before it is shown. */
    fun open(
        host: AppCompatActivity,
        slug: String?,
        dirName: String,
        title: String,
        reader: ReadingSettingsPanel.Reader?,
        startTab: Int,
        setUpNovel: (NovelSettingsPanel) -> Unit = {},
        onClose: () -> Unit = {},
    ): Dialog {
        val root = host.layoutInflater.inflate(R.layout.settings_page, null)
        val dialog = Dialog(host, android.R.style.Theme_DeviceDefault_NoActionBar)
        root.findViewById<View>(R.id.pageBack).setOnClickListener { dialog.dismiss() }

        val reading = ReadingSettingsPanel(host, reader)
        reading.closePage = { dialog.dismiss() }
        root.findViewById<ViewGroup>(R.id.readingContent).addView(reading.view)
        val novel = if (slug.isNullOrEmpty()) null
        else NovelSettingsPanel(host, slug, dirName, title.ifEmpty { dirName }).also(setUpNovel)
        novel?.let { root.findViewById<ViewGroup>(R.id.novelContent).addView(it.view) }
        root.findViewById<View>(R.id.pageTabs).isVisible = novel != null
        root.findViewById<View>(R.id.pageTabsEdge).isVisible = novel != null

        var current = -1
        fun select(i: Int) {
            if (i == current) return
            if (current == TAB_NOVEL) novel?.hidden()
            current = i
            TABS.forEachIndexed { j, tab ->
                root.findViewById<View>(tab.page).isVisible = j == i
                root.findViewById<View>(tab.line).isInvisible = j != i
                root.findViewById<TextView>(tab.label)
                    .setTextColor(host.getColor(if (j == i) R.color.fg else R.color.muted))
            }
            if (i == TAB_NOVEL) novel?.shown()
        }
        TABS.forEachIndexed { i, tab -> root.findViewById<View>(tab.cell).setOnClickListener { select(i) } }

        dialog.setOnDismissListener {
            if (current == TAB_NOVEL) novel?.hidden()
            reading.close()
            onClose()
        }
        SystemBars.keepClear(root)
        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.show()
        select(if (novel == null) TAB_READING else startTab)
        return dialog
    }
}
