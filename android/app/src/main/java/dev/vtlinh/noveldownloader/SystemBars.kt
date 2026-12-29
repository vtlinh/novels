package dev.vtlinh.noveldownloader

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/* From Android 15 an app built for it (targetSdk 35) draws behind the status bar, the navigation bar, the
   camera cutout and the keyboard, where the system used to keep it clear of
   them. This keeps every screen where it was, over the app's own background.

   Only there: below Android 15 the system still does it, and the cutout and
   keyboard sizes it reports to a view it has already moved would be added a
   second time. */
object SystemBars {

    /* Every activity, once onCreate has filled it. A full-screen Dialog is a
       window of its own and has to call keepClear itself. */
    val activityWatch = object : ActivityCallbacks() {
        override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) =
            keepClear(activity.findViewById(android.R.id.content))
    }

    /* `root` fills its window and has no padding of its own */
    fun keepClear(root: View) {
        if (Build.VERSION.SDK_INT < 35) return
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val taken = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(taken.left, taken.top, taken.right, taken.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }
}
