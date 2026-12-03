package com.vellivex.messenger

import android.app.UiAutomation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/** Test only. Expand notification groups and scroll within the actual shade, never launch unrelated apps. */
internal class MessengerTestNotificationShade(private val since: Long) {
    private val expanded = mutableSetOf<String>()
    private var lastAttempt = 0L
    private var scrolls = 0
    var summary = ""
        private set

    /** Android's RemoteViews text index omits CallStyle's icon/bidirectional action spans.
     * Walk actual row children, then make a physical tap at the visible button's bounds. */
    fun tapCallAction(roots: List<AccessibilityNodeInfo>, label: String, automation: UiAutomation): Boolean {
        fun words(value: CharSequence?): String = value?.toString()?.filter { it.isLetter() }?.lowercase().orEmpty()
        for (root in roots) {
            for (row in root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/expandableNotificationRow")) {
                val nodes = descendants(row).filter { it.isVisibleToUser }
                if (nodes.none { words(it.text) == "vellivexcaller" || words(it.contentDescription) == "vellivexcaller" }) continue
                val action = nodes.firstOrNull { words(it.text) == words(label) || words(it.contentDescription) == words(label) } ?: continue
                val bounds = Rect().also(action::getBoundsInScreen)
                if (bounds.isEmpty) continue
                val time = SystemClock.uptimeMillis()
                fun touch(type: Int): Boolean {
                    val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), type, bounds.exactCenterX(),
                        bounds.exactCenterY(), 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    return try { automation.injectInputEvent(event, true) } finally { event.recycle() }
                }
                if (!touch(MotionEvent.ACTION_DOWN)) continue
                SystemClock.sleep(70)
                if (touch(MotionEvent.ACTION_UP)) return true
            }
        }
        return false
    }

    fun reveal(roots: List<AccessibilityNodeInfo>) {
        val now = SystemClock.elapsedRealtime()
        if (now - since < 1000 || now - lastAttempt < 650) return
        val rows = roots.flatMap { it.findAccessibilityNodeInfosByViewId("com.android.systemui:id/expandableNotificationRow") }
            .filter { it.isVisibleToUser }
        // Descendants may belong to android's RemoteViews even when the SystemUI row owns their container.
        val labels = rows.map { row ->
            val nodes = descendants(row).filter { it.isVisibleToUser }
            nodes.flatMap { node -> listOfNotNull(node.text, node.contentDescription).map(CharSequence::toString) }
                .filterNot { it.isBlank() }.map { it.replace(Regex("[A-Za-z0-9+./_=-]{18,}|\\S+@\\S+|!\\S+:\\S+"), "[redacted]").take(54) }
                .distinct().take(12).joinToString(" | ")
        }
        if (labels.isNotEmpty()) summary = labels.take(10).joinToString("; ")
        for ((index, row) in rows.withIndex()) {
            val description = labels[index]
            val bounds = Rect().also(row::getBoundsInScreen)
            val key = "$description/$bounds"
            if (key in expanded || row.actionList.any { it.id == AccessibilityNodeInfo.ACTION_COLLAPSE }) continue
            // Expanding a group is safe even when Android initially shows only its generic summary.
            val expand = descendants(row).firstOrNull { it.isVisibleToUser && it.isClickable &&
                it.contentDescription?.toString()?.contains("expand", ignoreCase = true) == true &&
                (it.viewIdResourceName?.contains("expand", ignoreCase = true) == true) }
            if (row.performAction(AccessibilityNodeInfo.ACTION_EXPAND) ||
                expand?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                expanded += key
                lastAttempt = now
                return
            }
        }
        if (scrolls < 5 && now - since >= 2500 + scrolls * 1400) {
            val stack = roots.firstNotNullOfOrNull {
                it.findAccessibilityNodeInfosByViewId("com.android.systemui:id/notification_stack_scroller").firstOrNull { n -> n.isVisibleToUser }
            } ?: return
            val action = if (scrolls == 0 || scrolls > 2) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            stack.performAction(action)
            scrolls++
            lastAttempt = now
        }
    }

    private fun descendants(parent: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val found = ArrayList<AccessibilityNodeInfo>()
        queue.addLast(parent)
        while (queue.isNotEmpty() && found.size < 160) {
            val node = queue.removeFirst()
            found += node
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return found
    }

    fun saveSyntheticFailure(context: Context, automation: UiAutomation) {
        if (Build.HARDWARE !in setOf("ranchu", "goldfish")) return
        val windows = automation.windows.mapNotNull { it.root }
        if (windows.any { it.packageName?.toString() !in setOf("com.android.systemui", "com.android.launcher3", "android") } ||
            windows.none { root -> root.packageName == "com.android.systemui" && root
                .findAccessibilityNodeInfosByViewId("com.android.systemui:id/notification_stack_scroller").any { it.isVisibleToUser } }) return
        val image = automation.takeScreenshot() ?: return
        // The runner only reports generic on-screen action labels from OCR, never the screenshot.
        try { File(context.cacheDir, "synthetic-call-shade.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { image.recycle() }
    }
}
