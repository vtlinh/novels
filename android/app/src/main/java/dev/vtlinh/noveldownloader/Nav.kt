package dev.vtlinh.noveldownloader

import android.app.Activity
import android.content.Intent
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout

/* The hamburger destinations shared by Library and Documents. One place
   so a new section cannot be added to the XML and missed on one of the
   screens. Logs sits above Settings. The chapter list is a drill-in
   and uses ← instead. */
object Nav {

    enum class Screen { LIBRARY, DOCUMENTS }

    /* The Library already open further down comes to the front, rather than a
       second one on top of it. REORDER_TO_FRONT, not CLEAR_TOP: clearing would
       destroy a reader that's reading aloud. */
    fun openLibrary(from: Activity) = from.startActivity(
        Intent(from, NovelListActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
    )

    fun bindDrawer(activity: AppCompatActivity, here: Screen) {
        val drawer = activity.findViewById<DrawerLayout>(R.id.drawerLayout)
        activity.findViewById<TextView>(R.id.menuBtn).setOnClickListener {
            drawer.openDrawer(GravityCompat.START)
        }
        fun bind(id: Int, go: () -> Unit) {
            activity.findViewById<TextView>(id).setOnClickListener {
                drawer.closeDrawer(GravityCompat.START)
                go()
            }
        }
        fun open(screen: Class<out Activity>, flags: Int = 0) =
            activity.startActivity(Intent(activity, screen).addFlags(flags))

        bind(R.id.navBrowser) { open(BrowserActivity::class.java) }
        bind(R.id.navNovels) {
            if (here != Screen.LIBRARY) {
                openLibrary(activity)
                /* leave the documents list rather than stacking another
                   top-level screen on it */
                activity.finish()
            }
        }
        bind(R.id.navDocuments) {
            if (here != Screen.DOCUMENTS) {
                open(DocumentListActivity::class.java, Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
        }
        bind(R.id.navLogs) { open(LogsActivity::class.java) }
        bind(R.id.navSettings) { open(SettingsActivity::class.java) }
        bind(R.id.navAbout) { open(AboutActivity::class.java) }
    }
}
