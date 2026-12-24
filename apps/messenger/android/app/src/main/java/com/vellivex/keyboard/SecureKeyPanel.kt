package com.vellivex.keyboard

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

internal fun View.protectKeyView() {
    isSaveEnabled = false
    isSaveFromParentEnabled = false
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    if (Build.VERSION.SDK_INT >= 30)
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
}

internal fun Context.keyDp(size: Int): Int =
    (resources.displayMetrics.density * size + 0.5f).toInt()

internal const val VELLIVEX_BLUE = 0xff1565c0.toInt()

/** An input-only panel. No Editable, IME connection, clipboard, analytics or saved state. */
internal class SecureKeyPanel(
    context: Context,
    val keys: SecureKeyLayout,
    private val secret: Boolean,
    private val insert: (String) -> Boolean,
    private val backspace: () -> Unit,
    private val actionLabel: String,
    private val action: () -> Unit,
    private val switchKeyboard: (() -> Unit)? = null,
    private val appDefault: (() -> String)? = null,
    private val setAppDefault: ((Boolean) -> Unit)? = null,
    private val decimal: Boolean = false,
    private val signed: Boolean = false,
    private val allowNewline: Boolean = false,
    private val dateTime: Boolean = false
) : LinearLayout(context) {
    private val options = keys.options
    private val light = options.theme == KeyTheme.Light
    private val paper = when (options.theme) {
        KeyTheme.Light -> Color.rgb(221, 235, 250)
        KeyTheme.Dark -> Color.rgb(16, 27, 44)
        KeyTheme.Oled -> Color.BLACK
    }
    private fun adjust(color: Int, percent: Int): Int {
        fun scaled(channel: Int) = (channel * percent / 100).coerceIn(0, 255)
        return Color.rgb(scaled(Color.red(color)), scaled(Color.green(color)), scaled(Color.blue(color)))
    }
    private val surface = adjust(if (light) Color.WHITE else Color.rgb(48, 66, 91), options.brightness)
    private val ink = adjust(if (light) Color.rgb(13, 29, 52) else Color.WHITE,
        if (light) 200 - options.contrast else options.contrast)
    private var concealed = options.hidden
    private val appText = appDefault
    private var touching = false
    private var deferredSend = false
    private var temporary: TextView? = null
    private val dismissPreview = Runnable {
        temporary?.text = null
        temporary = null
    }

    init {
        protectKeyView()
        orientation = VERTICAL
        isMotionEventSplittingEnabled = false
        val margin = if (options.hand == KeyHand.Both) 0 else
            context.keyDp((resources.configuration.screenWidthDp / 7).coerceAtMost(86))
        setPadding(if (options.hand == KeyHand.Right) margin else 0, context.keyDp(2),
            if (options.hand == KeyHand.Left) margin else 0, context.keyDp(3))
        setBackgroundColor(adjust(paper, options.brightness))
        drawKeys()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) touching = true
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            if (deferredSend) {
                deferredSend = false
                confirmedSend()
            }
        }
        return handled
    }

    fun confirmedSend() {
        if (touching) deferredSend = true
        else if (keys.sent()) drawKeys()
    }

    fun newLine() = type("\n")

    override fun onDetachedFromWindow() {
        removeCallbacks(dismissPreview)
        dismissPreview.run()
        touching = false
        deferredSend = false
        super.onDetachedFromWindow()
    }

    private fun row(): LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        isMotionEventSplittingEnabled = false
        addViewToPanel(this)
    }
    private fun addViewToPanel(row: LinearLayout) {
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun LinearLayout.button(
        name: String, weight: Float = 1f, character: Boolean = false, primary: Boolean = false,
        description: String = name, height: Int = options.height, onClick: () -> Unit
    ): TextView {
        val hidden = character && concealed
        val label = TextView(context).apply {
            protectKeyView()
            text = if (hidden) "" else name
            contentDescription = if (hidden) "Hidden key" else description
            isFocusable = true
            isSoundEffectsEnabled = options.sound
            isHapticFeedbackEnabled = options.vibrate
            isLongClickable = false
            gravity = Gravity.CENTER
            textSize = if (character) 18f else 13f
            setTextColor(if (primary) Color.WHITE else if (character)
                Color.argb(255 * options.opacity / 100, Color.red(ink), Color.green(ink), Color.blue(ink))
                else if (light) Color.rgb(8, 38, 78) else Color.WHITE)
            val radius = context.keyDp(6).toFloat()
            fun plate(fill: Int) = GradientDrawable().apply {
                setColor(fill)
                cornerRadius = radius
            }
            val normal = plate(if (primary) VELLIVEX_BLUE else surface)
            background = if (options.animate) StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed),
                    plate(if (light && !primary) Color.rgb(147, 202, 255) else Color.rgb(10, 71, 143)))
                addState(intArrayOf(), normal)
            } else normal
            setOnClickListener {
                if (options.vibrate) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }
        val space = context.keyDp(options.gap)
        addView(label, LayoutParams(0, context.keyDp(height), weight).apply {
            setMargins(space, space, space, space)
        })
        return label
    }

    private var preview: TextView? = null
    private fun type(value: String) {
        if (!insert(value)) return
        if (keys.committed()) drawKeys()
        if (!secret && !concealed && options.previews && value.isNotBlank()) {
            removeCallbacks(dismissPreview)
            temporary = preview
            temporary?.text = value
            postDelayed(dismissPreview, 360)
        }
    }

    private fun drawKeys() {
        removeCallbacks(dismissPreview)
        dismissPreview.run()
        removeAllViews()
        val controls = row()
        controls.button(if (keys.secure) "Secure" else "Standard", primary = keys.secure, height = 40,
            description = if (secret) "Secure password mode" else "Toggle secure mode") {
            if (keys.toggleSecure()) drawKeys()
        }.isEnabled = !secret
        if (keys.secure) controls.button("Shuffle", height = 40) { keys.shuffle(); drawKeys() }
        controls.button(if (concealed) "Show keys" else "Hide keys", height = 40) {
            concealed = !concealed
            drawKeys()
        }
        if (switchKeyboard != null) controls.button("Switch", height = 40,
            description = "Choose another keyboard") { switchKeyboard.invoke() }
        if (appText != null && setAppDefault != null && !secret) {
            val defaults = row()
            defaults.button(appText.invoke(), height = 36) {
                setAppDefault.invoke(keys.secure)
                drawKeys()
            }
        }
        preview = if (options.previews && !secret && !concealed) TextView(context).apply {
            protectKeyView()
            gravity = Gravity.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            textSize = 18f
            setTextColor(if (light) Color.BLACK else Color.WHITE)
            this@SecureKeyPanel.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, context.keyDp(28)))
        } else null
        val rows = keys.rows()
        for ((index, labels) in rows.withIndex()) {
            val line = row()
            val lastPin = keys.pin && index == rows.lastIndex
            if (lastPin) line.button("⌫", description = "Backspace") { backspace() }
            labels.forEach { label -> line.button(label, character = true) { type(label) } }
            if (lastPin) line.button(actionLabel, primary = true) { action() }
        }
        if (keys.pin) {
            if (decimal || signed || dateTime) {
                val signs = row()
                if (signed) signs.button("−") { type("-") }
                if (decimal) signs.button(".") { type(".") }
                if (dateTime) listOf("/", ":", "-").forEach { signs.button(it) { type(it) } }
            }
            return
        }
        val modes = row()
        if (keys.page == KeyPage.Letters)
            modes.button("⇧", primary = keys.upperCase, description = "Shift") { keys.shift(); drawKeys() }
        else modes.button("ABC") { keys.show(KeyPage.Letters); drawKeys() }
        modes.button("123", primary = keys.page == KeyPage.Digits) { keys.show(KeyPage.Digits); drawKeys() }
        modes.button("#+=", primary = keys.page == KeyPage.Symbols) { keys.show(KeyPage.Symbols); drawKeys() }
        modes.button("🙂", description = "Emoji", primary = keys.page == KeyPage.Emoji) {
            keys.show(KeyPage.Emoji); drawKeys()
        }
        modes.button("⌫", description = "Backspace") { backspace() }
        val bottom = row()
        bottom.button("Space", weight = 2.5f) { type(" ") }
        if (allowNewline) bottom.button("↵", description = "New line") { type("\n") }
        bottom.button(actionLabel, primary = true) { action() }
    }
}
