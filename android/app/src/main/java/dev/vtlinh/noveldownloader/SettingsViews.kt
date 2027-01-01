package dev.vtlinh.noveldownloader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import androidx.appcompat.app.AlertDialog

/* What the settings screens share: the app-wide Settings, one novel's own
   settings, and the links and dialogs that lead there. */

/* The help icon. Keep `message` in everyday words. What the reader will see,
   not how the machine does it: this is how a new string reaches the user.
   Asked on each tap, because some answers change with the novel. */
fun View.showsHelp(title: String, message: () -> String) = setOnClickListener {
    AlertDialog.Builder(context)
        .setTitle(title)
        .setMessage(message())
        .setPositiveButton("OK", null)
        .show()
}

/* Shows `on`, and calls `changed` for the reader's own taps: showing it again
   after a reload is not one. */
fun CheckBox.bind(on: Boolean, changed: (Boolean) -> Unit) {
    setOnCheckedChangeListener(null)
    isChecked = on
    setOnCheckedChangeListener { _, checked -> changed(checked) }
}

/* off and faded: there is nothing here to choose */
fun CheckBox.offered(yes: Boolean) {
    isEnabled = yes
    alpha = if (yes) 1f else 0.5f
}

/* save as soon as the user moves on to something else */
fun EditText.onLeft(save: () -> Unit) = setOnFocusChangeListener { _, hasFocus ->
    if (!hasFocus) save()
}

/* The whole number typed here, kept inside `range`, or `default` when it is
   not one. The field then shows what was taken. */
fun EditText.settleNumber(default: Int, range: IntRange): Int {
    val typed = text.toString()
    val n = typed.trim().toIntOrNull()?.coerceIn(range) ?: default
    if (typed != n.toString()) setText(n.toString())
    return n
}

/* in the phone's browser; nothing happens on a phone without one */
fun Context.openLink(url: String) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: Exception) {}
}

const val ANTHROPIC_KEYS_URL = "https://console.anthropic.com/settings/keys"
