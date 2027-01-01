package dev.vtlinh.noveldownloader

import android.content.Context
import android.content.SharedPreferences

/* Everything the app remembers outside its database: settings, and what
   each novel is marked with. */
val Context.appPrefs: SharedPreferences get() = getSharedPreferences("app", Context.MODE_PRIVATE)

/* The folder the reader picked for their library, null until they pick one.
   Rows in the database are kept per folder under this same text. */
val SharedPreferences.libraryFolder: String? get() = getString(TREE_KEY, null)

/* Set by LibraryFile only, once what the folder already holds has been read. */
internal const val TREE_KEY = "tree"

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
