package dev.vtlinh.noveldownloader

import android.content.Context

object Compression {
    fun enabled(context: Context): Boolean = context.appPrefs.getBoolean("compressNovels", true)
}
