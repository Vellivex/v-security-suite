package com.vellivex.keyboard

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.ScrollView
import android.widget.TextView
import java.security.MessageDigest

internal const val KEYBOARD_PREFS = "keyboard_controls"
internal const val START_SECURE = "start_secure"
internal const val APP_PREF = "mode."

internal data class KeyField(val password: Boolean, val numeric: Boolean, val action: Int, val multiline: Boolean) {
    companion object {
        fun resolve(inputType: Int, imeOptions: Int): KeyField {
            val type = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val password = when (type) {
                InputType.TYPE_CLASS_TEXT -> variation in setOf(
                    InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                )
                InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
            val noEnter = imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
            val action = if (noEnter) EditorInfo.IME_ACTION_NONE else imeOptions and EditorInfo.IME_MASK_ACTION
            return KeyField(password,
                type == InputType.TYPE_CLASS_NUMBER || type == InputType.TYPE_CLASS_PHONE ||
                    type == InputType.TYPE_CLASS_DATETIME,
                action,
                type == InputType.TYPE_CLASS_TEXT && inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
        }
    }
}

internal fun appPreference(packageName: String): String = APP_PREF +
    MessageDigest.getInstance("SHA-256").digest(packageName.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

/**
 * Output only. Do not query the editor's selection or surrounding text. The only
 * persistent app data is a mode explicitly pinned by the user for a verified host.
 */
class VellivexInputMethod : InputMethodService() {
    private val prefs: SharedPreferences by lazy { getSharedPreferences(KEYBOARD_PREFS, MODE_PRIVATE) }
    private var holder: ScrollView? = null
    private var layout: SecureKeyLayout? = null
    private var generation = 0L

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        window.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        return object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val max = context.keyDp(resources.configuration.screenHeightDp * 72 / 100)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
            }
        }.apply {
            protectKeyView()
            holder = this
        }
    }

    private fun locked(): Boolean = getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false

    private fun clearPanel() {
        ++generation
        layout?.clear()
        layout = null
        holder?.removeAllViews()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        clearPanel()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        clearPanel()
        super.onFinishInput()
    }

    override fun onDestroy() {
        clearPanel()
        holder = null
        super.onDestroy()
    }

    private fun hostPreference(info: EditorInfo): String? {
        val claimed = info.packageName?.takeIf { it.isNotBlank() } ?: return null
        val uid = currentInputBinding?.uid ?: return null
        val trusted = runCatching { packageManager.getPackagesForUid(uid)?.contains(claimed) == true }
        return if (trusted.getOrDefault(false)) appPreference(claimed) else null
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        clearPanel()
        val root = holder ?: return
        if (info == null || locked()) {
            root.addView(TextView(this).apply {
                text = "Unlock Android to type"
                setPadding(32, 32, 32, 32)
            })
            return
        }
        val session = generation
        fun activeConnection(): InputConnection? =
            if (generation == session && !locked()) currentInputConnection else null
        val field = KeyField.resolve(info.inputType, info.imeOptions)
        val preference = if (field.password) null else hostPreference(info)
        val default = prefs.getBoolean(START_SECURE, false)
        val keys = SecureKeyLayout(KeyOptionsStore(prefs).read(),
            secure = preference?.let { prefs.getBoolean(it, default) } ?: default,
            pin = field.numeric, password = field.password)
        layout = keys
        keys.opened(sendAvailable = field.action == EditorInfo.IME_ACTION_SEND)
        val caption = when (field.action) {
            EditorInfo.IME_ACTION_SEND -> "Send"
            EditorInfo.IME_ACTION_NEXT -> "Next"
            EditorInfo.IME_ACTION_PREVIOUS -> "Previous"
            EditorInfo.IME_ACTION_GO -> "Go"
            EditorInfo.IME_ACTION_SEARCH -> "Search"
            EditorInfo.IME_ACTION_DONE -> "Done"
            else -> "Enter"
        }
        val number = info.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER
        val dateTime = info.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_DATETIME
        lateinit var keyboard: SecureKeyPanel
        keyboard = SecureKeyPanel(this, keys, field.password,
            insert = { value -> activeConnection()?.commitText(value, 1) == true },
            backspace = {
                val connection = activeConnection()
                if (connection != null && !connection.deleteSurroundingTextInCodePoints(1, 0)) {
                    connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                    connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                }
            },
            actionLabel = caption,
            action = {
                val connection = activeConnection()
                if (connection != null) {
                    if (caption == "Enter") {
                        if (field.multiline) {
                            keyboard.newLine()
                        } else {
                            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                        }
                    } else if (connection.performEditorAction(field.action) &&
                        field.action == EditorInfo.IME_ACTION_SEND && session == generation) {
                        keyboard.confirmedSend()
                    }
                }
            },
            switchKeyboard = {
                if (session == generation && !locked())
                    getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
            },
            appDefault = preference?.let { key ->
                {
                    when {
                        !prefs.contains(key) -> "Remember this mode for this app"
                        prefs.getBoolean(key, false) != keys.secure -> "Update this app to the current mode"
                        else -> "Forget this app’s mode"
                    }
                }
            },
            setAppDefault = preference?.let { key ->
                { secure ->
                    if (session == generation && !locked()) {
                        val editor = prefs.edit()
                        if (prefs.contains(key) && prefs.getBoolean(key, false) == secure) editor.remove(key)
                        else editor.putBoolean(key, secure)
                        editor.apply()
                    }
                }
            },
            decimal = number && !field.password && info.inputType and InputType.TYPE_NUMBER_FLAG_DECIMAL != 0,
            signed = number && !field.password && info.inputType and InputType.TYPE_NUMBER_FLAG_SIGNED != 0,
            allowNewline = field.multiline && caption != "Enter",
            dateTime = dateTime)
        root.addView(keyboard)
        root.scrollTo(0, 0)
    }
}
