package dev.vtlinh.noveldownloader

import android.content.Context

/* Settings → Language → English only. Hides what is only there for reading
   Vietnamese novels: translation, and the Vietnamese sites on the Browse
   page. A Vietnamese novel still downloads, reads and is read aloud as
   always. Every stored translate answer is kept, so turning this off brings
   things back as they were. */
object EnglishOnly {

    private const val KEY = "englishOnly"

    private fun prefs(context: Context) =
        context.getSharedPreferences("app", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY, false)

    fun set(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY, on).apply()
    }
}
