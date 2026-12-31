package dev.vtlinh.noveldownloader

import android.content.Context
import android.content.SharedPreferences

/* Everything the app remembers outside its database: settings, and what
   each novel is marked with. */
val Context.appPrefs: SharedPreferences get() = getSharedPreferences("app", Context.MODE_PRIVATE)

/* The folder the reader picked for their library, null until they pick one.
   Rows in the database are kept per folder under this same text. */
var SharedPreferences.libraryFolder: String?
    get() = getString("tree", null)
    set(folder) = edit().putString("tree", folder).apply()

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
