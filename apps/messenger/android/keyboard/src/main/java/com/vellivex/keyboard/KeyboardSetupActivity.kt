package com.vellivex.keyboard

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class KeyboardSetupActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val prefs = getSharedPreferences(KEYBOARD_PREFS, MODE_PRIVATE)
        val scroll = ScrollView(this).apply {
            protectKeyView()
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = context.keyDp(20)
            setPadding(margin, margin, margin, margin)
        }
        scroll.addView(form)
        setContentView(scroll)
        scroll.requestApplyInsets()

        fun copy(value: String, heading: Boolean = false) {
            form.addView(TextView(this).apply {
                text = value
                setTextColor(if (heading) VELLIVEX_BLUE else Color.rgb(20, 40, 66))
                if (heading) setTypeface(typeface, Typeface.BOLD)
                textSize = if (heading) 22f else 16f
                setPadding(0, context.keyDp(14), 0, context.keyDp(12))
            })
        }
        fun button(label: String, run: () -> Unit) {
            form.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { run() }
            })
        }
        copy("Vellivex Keyboard", true)
        copy("Type offline, with no typing history, suggestions or clipboard access. The app you type into receives your text and may store it. A camera can still film the screen.")
        copy("1. Enable Vellivex Keyboard in Android’s keyboard settings. Review Android’s keyboard warning before continuing.")
        button("Open Android keyboard settings") {
            runCatching { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }.onFailure {
                Toast.makeText(this, "Open Android Settings and search for On-screen keyboard.",
                    Toast.LENGTH_LONG).show()
            }
        }
        copy("2. Choose Vellivex Keyboard as your default. To switch back, tap Switch on the keyboard or use this button and choose your previous keyboard. You can then turn Vellivex off in Android settings.")
        button("Choose default keyboard") {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        }
        copy("Secure typing", true)
        copy("Tap Standard to shuffle the layout. Tap Secure to return to a fixed layout. Recognised password and PIN fields stay in Secure mode. Your device lock screen and apps with their own keypads control their own input.")
        form.addView(CheckBox(this).apply {
            text = "Start in Secure mode"
            isChecked = prefs.getBoolean(START_SECURE, false)
            setOnCheckedChangeListener { _, enabled -> prefs.edit().putBoolean(START_SECURE, enabled).apply() }
        })
        copy("Use Remember this mode on the keyboard to set a preference for a recognised app. Tap Forget to remove it. Settings take effect next time the keyboard opens.")
        button("Forget all app preferences") {
            val edit = prefs.edit()
            prefs.all.keys.filter { it.startsWith(APP_PREF) }.forEach { edit.remove(it) }
            edit.apply()
            Toast.makeText(this, "App preferences removed", Toast.LENGTH_SHORT).show()
        }
        copy("Layout and feedback", true)
        copy("After sending works when the app accepts the keyboard’s Send action. We cannot detect a send button inside another app. If there is no Send key, the layout shuffles on reopening. Tap Shuffle at any time.")
        form.addView(KeyOptionsUi(this, KeyOptionsStore(prefs)))
    }
}
