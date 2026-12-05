package com.uacompanion.riko

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Autonomous Android Accessibility Agent ("app me jake khud kre") allowing Yue
 * to inspect active app screens, tap buttons/chats, type into fields, scroll, and navigate.
 */
class YueAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen state is queried on demand via rootInActiveWindow during agent tool calls
    }

    override fun onInterrupt() {
        // No persistent speech queue owned here
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun inspectScreenSummary(): String {
        val root = rootInActiveWindow ?: return "No active app window visible to Accessibility."
        val pkg = root.packageName?.toString() ?: "unknown"
        val items = mutableListOf<String>()
        collectScreenNodes(root, items, maxItems = 45)
        root.recycle()

        if (items.isEmpty()) {
            return "Active app: $pkg (no interactive text/controls exposed)."
        }
        return buildString {
            appendLine("Active app package: $pkg")
            appendLine("Visible UI elements (${items.size}):")
            for ((idx, line) in items.withIndex()) {
                appendLine("${idx + 1}. $line")
            }
        }.take(3000)
    }

    fun clickByTarget(query: String): Pair<Boolean, String> {
        if (automationCancelled) return false to "Screen automation stopped by user."
        val clean = query.trim()
        if (clean.isBlank()) return false to "Empty target query"
        val root = rootInActiveWindow ?: return false to "No active window"

        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, candidates)

        var chosen: AccessibilityNodeInfo? = null
        // 1. Exact text or contentDescription match
        for (n in candidates) {
            val t = n.text?.toString()?.trim().orEmpty()
            val d = n.contentDescription?.toString()?.trim().orEmpty()
            if (t.equals(clean, ignoreCase = true) || d.equals(clean, ignoreCase = true)) {
                chosen = n
                break
            }
        }
        // 2. Partial contains match
        if (chosen == null) {
            for (n in candidates) {
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                val id = n.viewIdResourceName?.substringAfterLast('/').orEmpty()
                if (t.contains(clean, ignoreCase = true) ||
                    d.contains(clean, ignoreCase = true) ||
                    id.contains(clean, ignoreCase = true)
                ) {
                    chosen = n
                    break
                }
            }
        }

        if (chosen == null) {
            candidates.forEach { it.recycle() }
            return false to "No UI element matching '$clean' found on screen."
        }

        var clickable: AccessibilityNodeInfo? = chosen
        var hops = 0
        while (clickable != null && !clickable.isClickable && hops < 4) {
            clickable = clickable.parent
            hops++
        }

        var clicked = clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
        if (!clicked) {
            val rect = Rect()
            chosen.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                clicked = tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }

        candidates.forEach {
            if (it !== chosen && it !== clickable) {
                try {
                    it.recycle()
                } catch (_: Exception) {
                }
            }
        }
        return if (clicked) {
            true to "Tapped '$clean' on screen."
        } else {
            false to "Found '$clean' but could not click it."
        }
    }

    fun tapAt(x: Float, y: Float): Boolean {
        if (automationCancelled) return false
        val path = Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun typeIntoField(fieldHint: String, text: String): Pair<Boolean, String> {
        val root = rootInActiveWindow ?: return false to "No active window"
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, nodes)

        val editableNodes = nodes.filter { it.isEditable }
        val target = if (fieldHint.isNotBlank()) {
            editableNodes.firstOrNull { n ->
                val hint = (if (Build.VERSION.SDK_INT >= 26) n.hintText?.toString() else null).orEmpty()
                val desc = n.contentDescription?.toString().orEmpty()
                val cur = n.text?.toString().orEmpty()
                hint.contains(fieldHint, ignoreCase = true) ||
                    desc.contains(fieldHint, ignoreCase = true) ||
                    cur.contains(fieldHint, ignoreCase = true)
            } ?: editableNodes.firstOrNull { it.isFocused } ?: editableNodes.firstOrNull()
        } else {
            editableNodes.firstOrNull { it.isFocused } ?: editableNodes.firstOrNull()
        }

        if (target == null) {
            nodes.forEach { it.recycle() }
            return false to "No editable input field found on screen."
        }

        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        nodes.forEach {
            if (it !== target) {
                try {
                    it.recycle()
                } catch (_: Exception) {
                }
            }
        }
        return if (ok) {
            true to "Typed text into field (${text.take(40)})."
        } else {
            false to "Failed to inject text into input field."
        }
    }

    fun scrollScreen(direction: String): Pair<Boolean, String> {
        val dir = direction.trim().lowercase()
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f

        val path = Path().apply {
            when (dir) {
                "up" -> {
                    moveTo(cx, h * 0.32f)
                    lineTo(cx, h * 0.75f)
                }
                "left" -> {
                    moveTo(w * 0.2f, cy)
                    lineTo(w * 0.8f, cy)
                }
                "right" -> {
                    moveTo(w * 0.8f, cy)
                    lineTo(w * 0.2f, cy)
                }
                else -> {
                    moveTo(cx, h * 0.75f)
                    lineTo(cx, h * 0.30f)
                }
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        return if (ok) true to "Scrolled $dir" else false to "Scroll gesture rejected"
    }

    fun performSystemAction(action: String): Pair<Boolean, String> {
        val code = when (action.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false to "Unknown system action '$action'"
        }
        val ok = performGlobalAction(code)
        return if (ok) true to "Executed system action: $action" else false to "Action $action failed"
    }

    private fun collectScreenNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        maxItems: Int
    ) {
        if (out.size >= maxItems) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString()?.trim().orEmpty() else ""
        val label = listOf(text, desc, hint).firstOrNull { it.isNotBlank() }.orEmpty()

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val visible = rect.width() > 4 && rect.height() > 4

        if (visible && (label.isNotBlank() || node.isEditable || node.isClickable)) {
            val tag = when {
                node.isEditable -> "INPUT"
                node.isClickable -> "BTN"
                else -> "TXT"
            }
            val shown = label.ifBlank { node.viewIdResourceName?.substringAfterLast('/') ?: "control" }
                .replace('\n', ' ')
                .take(70)
            out.add("[$tag] \"$shown\" @(${rect.centerX()},${rect.centerY()})")
        }

        for (i in 0 until node.childCount) {
            if (out.size >= maxItems) break
            val child = node.getChild(i) ?: continue
            collectScreenNodes(child, out, maxItems)
        }
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAllNodes(child, out)
        }
    }

    companion object {
        @Volatile
        var instance: YueAccessibilityService? = null
            private set

        @Volatile
        var automationCancelled: Boolean = false
            private set

        @Volatile
        var currentAutomationStep: String = ""
            private set

        @Volatile
        var onAutomationStateChanged: ((Boolean, String) -> Unit)? = null

        fun notifyStep(step: String) {
            automationCancelled = false
            currentAutomationStep = step
            onAutomationStateChanged?.invoke(true, step)
        }

        fun stopAutomation() {
            automationCancelled = true
            currentAutomationStep = "Stopped"
            onAutomationStateChanged?.invoke(false, "Stopped by user")
        }

        fun resumeAutomation() {
            automationCancelled = false
            currentAutomationStep = ""
            onAutomationStateChanged?.invoke(false, "")
        }

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expected = ComponentName(context, YueAccessibilityService::class.java).flattenToString()
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                if (splitter.next().equals(expected, ignoreCase = true)) return true
            }
            return false
        }
    }
}
