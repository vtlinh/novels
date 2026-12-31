package dev.vtlinh.noveldownloader

import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/* The Reading tab of the settings page (SettingsPage): font size, pauses,
   all-caps, sleep timer, shake to reset. Everything here is a saved
   preference the reader reads when it opens, so the tab works from the
   chapter list too. `reader` is the reader this page was opened from, if
   any — it applies a change on the spot, and offers what only makes sense
   inside it: the language switch and the chapter picture button. */
class ReadingSettingsPanel(
    private val host: AppCompatActivity,
    private val reader: Reader?,
) {

    class Reader(
        val fontSp: () -> Float,
        val adjustFont: (Float) -> Unit,
        /* "Switch to English" or the like; null when there is no translation */
        val languageSwitch: String?,
        val toggleLanguage: () -> Unit,
        /* null hides the picture card (a document has none) */
        val bindImage: ((TextView, LinearLayout) -> Unit)?,
    )

    companion object {
        const val FONT_KEY = "readerFontSize"
        const val FONT_DEFAULT = 16f
        const val SLEEP_KEY = "sleepMinutes"
        fun savedFont(prefs: android.content.SharedPreferences): Float =
            prefs.getFloat(FONT_KEY, FONT_DEFAULT)
        fun stepFont(current: Float, delta: Float): Float = (current + delta).coerceIn(12f, 50f)
    }

    private val prefs = host.getSharedPreferences("app", android.content.Context.MODE_PRIVATE)

    val view = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }

    /* set by the page: closes it */
    var closePage: () -> Unit = {}

    private var saveSleep: () -> Unit = {}
    private var saveShake: () -> Unit = {}
    private var stopShakeTest: (() -> Unit)? = null

    private fun dp(v: Int): Int = (v * host.resources.displayMetrics.density).toInt()
    private fun color(id: Int) = host.getColor(id)

    init { build() }

    /* Persist the timer + shake settings and stop the shake tester. */
    fun close() {
        val before = sleepSettings()
        saveSleep()
        saveShake()
        stopShakeTest?.invoke()
        /* restarts a running countdown, so only for a real change */
        if (sleepSettings() != before) ReaderActivity.sleepSettingsChanged()
    }

    private fun sleepSettings() = Triple(
        prefs.getInt(SLEEP_KEY, 0), prefs.getBoolean(Shake.ENABLED_KEY, false), Shake.level(prefs),
    )

    private fun card(): LinearLayout {
        val c = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = androidx.core.content.ContextCompat.getDrawable(host, R.drawable.bg_settings_card)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        view.addView(
            c,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (view.childCount > 0) topMargin = dp(14) },
        )
        return c
    }

    private fun cardTitle(c: LinearLayout, t: String) = c.addView(
        TextView(host).apply {
            text = t; textSize = 16f; setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(color(R.color.fg))
        },
    )

    private fun hint(c: LinearLayout, t: String) = c.addView(
        TextView(host).apply {
            text = t; textSize = 12f; setTextColor(color(R.color.muted))
            setPadding(0, dp(6), 0, 0)
        },
    )

    /* label, −, the value, +. `step` gets -1 or +1 and stores the change. */
    private fun stepperRow(c: LinearLayout, label: String, value: () -> String, step: (Int) -> Unit) {
        val row = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(
            TextView(host).apply {
                text = label; textSize = 15f; setTextColor(color(R.color.fg))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val shown = TextView(host).apply {
            text = value(); textSize = 15f; setTextColor(color(R.color.fg))
            minWidth = dp(44); gravity = android.view.Gravity.CENTER
        }
        fun button(t: String, by: Int) = TextView(host).apply {
            text = t; textSize = 22f; setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(color(R.color.accent)); setPadding(dp(16), dp(2), dp(16), dp(2))
            isClickable = true; isFocusable = true
            setOnClickListener { step(by); shown.text = value() }
        }
        row.addView(button("−", -1))
        row.addView(shown)
        row.addView(button("+", +1))
        c.addView(row)
    }

    private fun checkbox(c: LinearLayout, label: String, checked: Boolean) =
        android.widget.CheckBox(host).apply {
            text = label
            textSize = 14f; setTextColor(color(R.color.fg))
            setPadding(dp(6), dp(10), 0, 0)
            isChecked = checked
        }.also { c.addView(it) }

    private fun build() {
        val ctx = host
        reader?.bindImage?.let { bind ->
            val img = card()
            val gen = TextView(ctx).apply {
                text = "Generate image"
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, dp(2))
                isFocusable = true
            }
            img.addView(gen)
            bind(gen, img)
        }

        /* ── Display: language + font ── */
        val disp = card()
        cardTitle(disp, "Display")
        val switchLabel = reader?.languageSwitch
        if (reader != null && switchLabel != null) {
            disp.addView(
                TextView(ctx).apply {
                    text = switchLabel
                    textSize = 15f; setTextColor(color(R.color.accent))
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setPadding(0, dp(12), 0, dp(6))
                    isClickable = true; isFocusable = true
                    setOnClickListener { closePage(); reader.toggleLanguage() }
                },
            )
        }
        fun fontNow(): Float = reader?.fontSp?.invoke() ?: savedFont(prefs)
        /* one-line preview of the current size (ellipsized, never wrapped) */
        val fontSample = TextView(ctx).apply {
            text = "The quick brown fox jumps over the lazy dog"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, fontNow())
            setTextColor(color(R.color.muted))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(10), 0, 0)
        }
        stepperRow(disp, "Font size", { fontNow().toInt().toString() }) { by ->
            if (reader != null) {
                reader.adjustFont(by.toFloat())
            } else {
                prefs.edit().putFloat(FONT_KEY, stepFont(fontNow(), by.toFloat())).apply()
            }
            fontSample.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontNow())
        }
        disp.addView(fontSample)

        /* ── Pause duration ── */
        val pauses = card()
        cardTitle(pauses, "Pause duration")
        fun pauseRow(label: String, key: String) {
            fun now() = prefs.getFloat(key, 0f)
            stepperRow(pauses, label, { TtsPause.format(now()) }) { by ->
                prefs.edit().putFloat(key, TtsPause.step(now(), by * TtsPause.STEP)).apply()
            }
        }
        pauseRow("Between sentences", TtsPause.SENTENCE_KEY)
        pauseRow("Between paragraphs", TtsPause.PARAGRAPH_KEY)
        pauseRow("Between chapters", TtsPause.CHAPTER_KEY)
        hint(pauses, "Seconds of silence after each sentence, paragraph, or chapter. The voice keeps going — it just says nothing for that long.")

        /* ── All-caps sentences ── */
        val caps = card()
        cardTitle(caps, "All-caps sentences")
        checkbox(
            caps, "Read them as lowercase",
            prefs.getBoolean(SpeechText.FOLD_ALL_CAPS_KEY, SpeechText.FOLD_ALL_CAPS_DEFAULT),
        ).setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(SpeechText.FOLD_ALL_CAPS_KEY, checked).apply()
        }
        hint(caps, "A sentence written in full capitals is spoken as ordinary text, and speech-edit replacements see the lowercase form. The page on screen does not change.")

        /* ── Sleep timer ── */
        val sleep = card()
        cardTitle(sleep, "Sleep timer")
        val sleepInput = android.widget.EditText(ctx).apply {
            setBackgroundResource(R.drawable.bg_input)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "0 = off"
            setTextColor(color(R.color.fg)); setHintTextColor(color(R.color.muted))
            textSize = 14f
            val cur = prefs.getInt(SLEEP_KEY, 0)
            if (cur > 0) setText(cur.toString())
        }
        sleep.addView(
            sleepInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )
        hint(sleep, "Stop reading after this many minutes. The timer restarts each time you press play. Blank or 0 turns it off. When it stops reading, an orange dot marks each chapter read since you last moved, on the novel's page and in the list you open while reading.")
        saveSleep = {
            val mins = sleepInput.text.toString().toIntOrNull() ?: 0
            prefs.edit().putInt(SLEEP_KEY, mins.coerceAtLeast(0)).apply()
        }

        /* ── Shake to reset ── */
        val shake = card()
        cardTitle(shake, "Shake to reset")
        val shakeCheck = checkbox(
            shake, "Reset the sleep timer when I shake the phone",
            prefs.getBoolean(Shake.ENABLED_KEY, false),
        )
        val startLevel = Shake.level(prefs)
        val shakeLabel = TextView(ctx).apply {
            text = "Shake threshold: $startLevel"; textSize = 13f
            setTextColor(color(R.color.muted)); setPadding(0, dp(12), 0, dp(4))
        }
        shake.addView(shakeLabel)
        val shakeBar = android.widget.SeekBar(ctx).apply {
            min = 1; max = 10; progress = startLevel
            // visible notch at each whole step so the slider reads as integer 1–10
            tickMark = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.seekbar_tick)
        }
        shake.addView(
            shakeBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        shakeBar.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, u: Boolean) {
                    shakeLabel.text = "Shake threshold: $p"
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
            },
        )
        hint(shake, "1 = the gentlest nudge (most sensitive), 10 = a firm shake. Shake the phone now to test — the status below flashes red when a shake passes this level.")
        /* live tester: flashes here so the threshold can be calibrated while
           this page is open (uses the slider's current level, not the saved one) */
        val shakeStatus = TextView(ctx).apply {
            text = "shaking — sleep timer reset"; textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(color(R.color.err)); setPadding(0, dp(12), 0, 0)
            visibility = android.view.View.INVISIBLE   // reserve space, no jump
        }
        shake.addView(shakeStatus)
        var shownAt = 0L
        stopShakeTest = Shake.watch(host, { shakeBar.progress }) {
            val now = System.currentTimeMillis()
            if (now - shownAt >= 2500) {
                shownAt = now
                shakeStatus.visibility = android.view.View.VISIBLE
                shakeStatus.postDelayed({ shakeStatus.visibility = android.view.View.INVISIBLE }, 2000)
            }
        }
        saveShake = {
            prefs.edit()
                .putBoolean(Shake.ENABLED_KEY, shakeCheck.isChecked)
                .putInt(Shake.LEVEL_KEY, shakeBar.progress)
                .apply()
        }
    }
}
