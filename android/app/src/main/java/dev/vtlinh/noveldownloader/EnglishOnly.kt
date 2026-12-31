package dev.vtlinh.noveldownloader

import android.content.Context

/* Settings → Language → English only. Hides what is only there for reading
   Vietnamese novels: translation, and the Vietnamese sites on the Browse
   page. A Vietnamese novel still downloads, reads and is read aloud as
   always. Every stored translate answer is kept, so turning this off brings
   things back as they were. */
object EnglishOnly {

    private const val KEY = "englishOnly"

    fun enabled(context: Context): Boolean = context.appPrefs.getBoolean(KEY, false)

    fun set(context: Context, on: Boolean) {
        context.appPrefs.edit().putBoolean(KEY, on).apply()
    }
}
