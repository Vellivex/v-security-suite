package com.vellivex.keyboard

import android.content.Context
import android.content.SharedPreferences
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** The store accepts a closed set of layout preferences. It has no text-input API. */
internal class KeyOptionsStore(private val prefs: SharedPreferences) {
    fun read(): KeyOptions = runCatching {
        KeyOptions(
            trigger = ShuffleTrigger.valueOf(prefs.getString("keys.trigger", null) ?: "Open"),
            interval = prefs.getInt("keys.interval", 4),
            language = KeyLanguage.valueOf(prefs.getString("keys.language", null) ?: "English"),
            theme = KeyTheme.valueOf(prefs.getString("keys.theme", null) ?: "Dark"),
            hand = KeyHand.valueOf(prefs.getString("keys.hand", null) ?: "Both"),
            height = prefs.getInt("keys.height", 48),
            gap = prefs.getInt("keys.gap", 2),
            brightness = prefs.getInt("keys.brightness", 100),
            contrast = prefs.getInt("keys.contrast", 100),
            opacity = prefs.getInt("keys.opacity", 100),
            hidden = prefs.getBoolean("keys.hidden", false),
            sound = prefs.getBoolean("keys.sound", false),
            vibrate = prefs.getBoolean("keys.vibrate", false),
            animate = prefs.getBoolean("keys.animate", false),
            previews = prefs.getBoolean("keys.previews", false)
        )
    }.getOrDefault(KeyOptions())

    fun save(value: KeyOptions) {
        prefs.edit().putString("keys.trigger", value.trigger.name).putInt("keys.interval", value.interval)
            .putString("keys.language", value.language.name).putString("keys.theme", value.theme.name)
            .putString("keys.hand", value.hand.name).putInt("keys.height", value.height)
            .putInt("keys.gap", value.gap).putInt("keys.brightness", value.brightness)
            .putInt("keys.contrast", value.contrast).putInt("keys.opacity", value.opacity)
            .putBoolean("keys.hidden", value.hidden).putBoolean("keys.sound", value.sound)
            .putBoolean("keys.vibrate", value.vibrate).putBoolean("keys.animate", value.animate)
            .putBoolean("keys.previews", value.previews).apply()
    }
}

internal class KeyOptionsUi(
    context: Context, private val store: KeyOptionsStore
) : LinearLayout(context) {
    private var options = store.read()

    init {
        orientation = VERTICAL
        protectKeyView()
        buildControls()
    }

    private fun save(next: KeyOptions) {
        options = next
        store.save(next)
    }

    private fun buildControls() {
        removeAllViews()
        cycle("Shuffle", ShuffleTrigger.entries.map { it.label }, options.trigger.ordinal) {
            save(options.copy(trigger = ShuffleTrigger.entries[it]))
        }
        slider("Characters per shuffle in count mode", 2..100, options.interval) {
            save(options.copy(interval = it))
        }
        cycle("Layout", KeyLanguage.entries.map { it.name }, options.language.ordinal) {
            save(options.copy(language = KeyLanguage.entries[it]))
        }
        cycle("Theme", KeyTheme.entries.map { it.label }, options.theme.ordinal) {
            save(options.copy(theme = KeyTheme.entries[it]))
        }
        cycle("Hands", KeyHand.entries.map { it.name }, options.hand.ordinal) {
            save(options.copy(hand = KeyHand.entries[it]))
        }
        slider("Key height", 36..68, options.height) { save(options.copy(height = it)) }
        slider("Spacing", 0..4, options.gap) { save(options.copy(gap = it)) }
        slider("Keyboard brightness", 60..120, options.brightness) { save(options.copy(brightness = it)) }
        slider("Key contrast", 60..120, options.contrast) { save(options.copy(contrast = it)) }
        slider("Label opacity", 20..100, options.opacity) { save(options.copy(opacity = it)) }
        check("Hide labels until I tap Show keys", options.hidden) { save(options.copy(hidden = it)) }
        check("Key sound", options.sound) { save(options.copy(sound = it)) }
        check("Vibration", options.vibrate) { save(options.copy(vibrate = it)) }
        check("Key animation", options.animate) { save(options.copy(animate = it)) }
        check("Character previews except in passwords", options.previews) { save(options.copy(previews = it)) }
        addView(Button(context).apply {
            text = "Restore keyboard appearance and controls"
            isAllCaps = false
            setOnClickListener { save(KeyOptions()); buildControls() }
        })
    }

    private fun cycle(label: String, items: List<String>, current: Int, changed: (Int) -> Unit) {
        var index = current
        addView(Button(context).apply {
            isAllCaps = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            fun describe() { text = label + " · " + items[index] + "  ›" }
            describe()
            setOnClickListener { index = (index + 1) % items.size; changed(index); describe() }
        })
    }

    private fun check(label: String, value: Boolean, changed: (Boolean) -> Unit) {
        addView(CheckBox(context).apply {
            text = label
            isChecked = value
            setOnCheckedChangeListener { _, checked -> changed(checked) }
        })
    }

    private fun slider(label: String, range: IntRange, current: Int, changed: (Int) -> Unit) {
        val title = TextView(context).apply { text = "$label · $current" }
        addView(title)
        addView(SeekBar(context).apply {
            max = range.last - range.first
            progress = current - range.first
            contentDescription = label
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                    if (!user) return
                    val actual = range.first + value
                    title.text = "$label · $actual"
                    changed(actual)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }, ViewGroup.LayoutParams.MATCH_PARENT, context.keyDp(48))
    }
}
