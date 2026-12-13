package com.uacompanion.riko

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Autonomous Android Accessibility Agent allowing Yue to inspect visible UI trees,
 * tap exact controls or search results, scroll, type, and verify automation outcomes.
 */
class YueAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        recordDiag("CONNECTED", "Accessibility service bound to Android window hierarchy")
        onConnectionChanged?.invoke(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen state is queried on demand via rootInActiveWindow during agent tool calls
    }

    override fun onInterrupt() {
        recordDiag("INTERRUPT", "Accessibility service interrupted by system")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
            recordDiag("UNBIND", "Accessibility service unbound by Android")
            onConnectionChanged?.invoke(false)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            recordDiag("DESTROYED", "Accessibility service destroyed")
            onConnectionChanged?.invoke(false)
        }
        super.onDestroy()
    }

    fun getForegroundPackage(): String? {
        return try {
            rootInActiveWindow?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
    }

    fun inspectScreenSummary(): String {
        val root = rootInActiveWindow ?: return "No active app window visible to Accessibility."
        val pkg = root.packageName?.toString() ?: "unknown"
        val items = mutableListOf<String>()
        collectScreenNodes(root, items, maxItems = 50)
        safeRecycle(root)

        if (items.isEmpty()) {
            return "Active app: $pkg (no interactive text/controls exposed)."
        }
        return buildString {
            appendLine("Active app package: $pkg")
            appendLine("Visible UI elements (${items.size}):")
            for ((idx, line) in items.withIndex()) {
                appendLine("${idx + 1}. $line")
            }
        }.take(3400)
    }

    /**
     * Checks whether the foreground app clearly exposes an active Pause/Playing indicator
     * (used as secondary signal when Notification Listener isn't enabled).
     */
    fun hasVisiblePlaybackPauseControl(expectedTitle: String = ""): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = collectUniqueNodes(root)
        val normTitle = expectedTitle.trim().lowercase(Locale.US)
        var sawPause = false
        var sawTitle = normTitle.isBlank()
        for (n in nodes) {
            val t = n.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val d = n.contentDescription?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val id = n.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
            if (d == "pause" || d.startsWith("pause ") || t == "pause" || id.contains("pause")) {
                sawPause = true
            }
            if (normTitle.isNotBlank() && (t.contains(normTitle) || d.contains(normTitle))) {
                sawTitle = true
            }
        }
        recycleAll(nodes)
        return sawPause && sawTitle
    }

    /**
     * Smart selector for music & YouTube search pages (YouTube, Spotify, YouTube Music, Apple Music, etc.):
     * finds clickable track/video rows or Play buttons rather than tapping Search bars, Shorts, ads, or nav tabs.
     * Supports selecting nth result (resultIndex) and skipping previously tried labels for "play another one".
     */
    fun clickMusicSearchResult(
        songTitle: String,
        artist: String = "",
        expectedPackage: String? = null,
        resultIndex: Int = 0,
        excludeLabels: Set<String> = emptySet()
    ): Pair<Boolean, String> {
        if (automationCancelled) return false to "Screen automation stopped by user."
        val root = rootInActiveWindow ?: return false to "No active window visible"
        val fgPkg = root.packageName?.toString().orEmpty()
        if (!expectedPackage.isNullOrBlank() &&
            fgPkg.isNotBlank() &&
            !fgPkg.equals(expectedPackage, ignoreCase = true)
        ) {
            val bothMusic = fgPkg.contains("music", true) || fgPkg.contains("spotify", true) || fgPkg.contains("youtube", true)
            if (!bothMusic) {
                safeRecycle(root)
                return false to "Expected $expectedPackage in foreground but active app is $fgPkg"
            }
        }

        val screenH = resources.displayMetrics.heightPixels
        val nodes = collectUniqueNodes(root)
        val cleanTitle = songTitle.trim().lowercase(Locale.US)
        val cleanArtist = artist.trim().lowercase(Locale.US)
        val titleWords = cleanTitle.split(Regex("\\s+")).filter { it.length >= 2 }

        data class ScoredCandidate(
            val node: AccessibilityNodeInfo,
            val score: Int,
            val label: String,
            val top: Int
        )

        val scoredCandidates = mutableListOf<ScoredCandidate>()
        val seenLabels = HashSet<String>()

        val navIgnore = setOf(
            "home", "search", "your library", "library", "explore", "samples",
            "shorts", "subscriptions", "premium", "create", "back", "clear", "voice search",
            "filters", "more options", "account", "cast", "notifications", "you"
        )

        for (n in nodes) {
            if (n.isEditable) continue
            val rect = Rect()
            n.getBoundsInScreen(rect)
            if (rect.width() < 24 || rect.height() < 24) continue
            if (rect.top > (screenH * 0.89).toInt()) continue

            val ownText = n.text?.toString()?.trim().orEmpty()
            val ownDesc = n.contentDescription?.toString()?.trim().orEmpty()
            val childText = buildSubtreeLabel(n)
            val combined = "$ownText $ownDesc $childText".trim().lowercase(Locale.US)
            if (combined.isBlank()) continue

            val ownLow = ownText.lowercase(Locale.US)
            val descLow = ownDesc.lowercase(Locale.US)
            if (navIgnore.contains(ownLow) || navIgnore.contains(descLow)) continue
            if (rect.top < (screenH * 0.14).toInt() && (combined.contains("search") && !combined.contains("top result"))) {
                continue
            }
            if (combined.startsWith("sponsored") || combined.contains("ad ·") || ownLow == "ad") {
                continue
            }

            var score = 0
            val clickableTarget = findClickableAncestor(n) != null
            if (clickableTarget || n.isClickable) score += 25 else continue

            if (cleanTitle.isNotBlank() && combined.contains(cleanTitle)) {
                score += 110
            } else if (titleWords.isNotEmpty()) {
                val hits = titleWords.count { combined.contains(it) }
                if (hits == titleWords.size) score += 85
                else if (hits > 0 && hits * 2 >= titleWords.size) score += 45
            }

            if (cleanArtist.isNotBlank() && combined.contains(cleanArtist)) {
                score += 50
            }
            if (descLow == "play" || ownLow == "play" || descLow.startsWith("play ")) {
                if (!descLow.contains("playlist") && !descLow.contains("play next")) {
                    score += 65
                }
            }
            if (combined.contains("song") || combined.contains("top result") || combined.contains("track") ||
                combined.contains("official") || combined.contains("video") || combined.contains("views")
            ) {
                score += 18
            }
            if (rect.top in (screenH * 0.16).toInt()..(screenH * 0.78).toInt()) {
                score += 12
            }

            if (score >= 60) {
                val labelKey = combined.take(65)
                if (seenLabels.add(labelKey)) {
                    scoredCandidates.add(ScoredCandidate(n, score, labelKey, rect.top))
                }
            }
        }

        val ordered = scoredCandidates
            .sortedWith(compareByDescending<ScoredCandidate> { it.score }.thenBy { it.top })
            .filter { cand -> excludeLabels.none { prev -> prev.equals(cand.label, ignoreCase = true) } }

        val fallbackList = if (ordered.isNotEmpty()) ordered else scoredCandidates.sortedByDescending { it.score }
        val picked = fallbackList.getOrNull(resultIndex.coerceIn(0, (fallbackList.size - 1).coerceAtLeast(0)))

        if (picked == null) {
            recycleAll(nodes)
            return false to "No matching clickable track or video result for '$songTitle' in $fgPkg"
        }

        val clickable = findClickableAncestor(picked.node) ?: picked.node
        var clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            val rect = Rect()
            picked.node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                clicked = tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }
        recycleAll(nodes)
        return if (clicked) {
            true to "Tapped result '${picked.label}' in $fgPkg"
        } else {
            false to "Found '${picked.label}' but click action was rejected"
        }
    }

    /**
     * Searches inside the currently foregrounded app by locating an active search field
     * or tapping a visible Search button first, typing the query, and submitting IME Enter.
     */
    fun searchInForegroundApp(query: String): Pair<Boolean, String> {
        if (automationCancelled) return false to "Screen automation stopped by user."
        val clean = query.trim()
        if (clean.isBlank()) return false to "Empty search query"

        var (typed, msg) = typeIntoField("search", clean)
        if (!typed) {
            val (openedSearch, _) = clickByTarget("Search")
            if (openedSearch) {
                android.os.SystemClock.sleep(500L)
                val secondTry = typeIntoField("", clean)
                typed = secondTry.first
                msg = secondTry.second
            }
        }
        if (typed && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            clickByTarget("Search")
        }
        return if (typed) {
            true to "Searched '$clean' on screen ($msg)"
        } else {
            false to "Could not find a search box on current screen ($msg)"
        }
    }

    fun clickByTarget(query: String): Pair<Boolean, String> {
        if (automationCancelled) return false to "Screen automation stopped by user."
        val clean = query.trim()
        if (clean.isBlank()) return false to "Empty target query"
        val root = rootInActiveWindow ?: return false to "No active window"

        val candidates = collectUniqueNodes(root)
        var chosen: AccessibilityNodeInfo? = null
        // 1. Exact text or contentDescription match (prefer non-editable)
        for (n in candidates) {
            if (n.isEditable) continue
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
                if (n.isEditable && clean.length > 3) continue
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
            recycleAll(candidates)
            return false to "No UI element matching '$clean' found on screen."
        }

        val clickable = findClickableAncestor(chosen)
        var clicked = clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
        if (!clicked) {
            val rect = Rect()
            chosen.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                clicked = tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }

        recycleAll(candidates)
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
        val nodes = collectUniqueNodes(root)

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
            recycleAll(nodes)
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
        recycleAll(nodes)
        return if (ok) {
            true to "Typed text into field (${text.take(40)})."
        } else {
            false to "Failed to inject text into input field."
        }
    }

    fun scrollScreen(direction: String): Pair<Boolean, String> {
        val dir = direction.trim().lowercase(Locale.US)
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
        val code = when (action.trim().lowercase(Locale.US)) {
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

    private fun findClickableAncestor(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = start
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable) return cur
            cur = cur.parent
            hops++
        }
        return null
    }

    private fun buildSubtreeLabel(node: AccessibilityNodeInfo, depth: Int = 0): String {
        if (depth > 2) return ""
        val sb = StringBuilder()
        for (i in 0 until minOf(node.childCount, 6)) {
            val ch = node.getChild(i) ?: continue
            val t = ch.text?.toString()?.trim().orEmpty()
            val d = ch.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotBlank()) sb.append(t).append(' ')
            if (d.isNotBlank()) sb.append(d).append(' ')
            if (depth < 2 && sb.length < 100) {
                val inner = buildSubtreeLabel(ch, depth + 1)
                if (inner.isNotBlank()) sb.append(inner).append(' ')
            }
        }
        return sb.toString().trim()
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

    private fun collectUniqueNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val seenIds = HashSet<Int>()
        fun walk(node: AccessibilityNodeInfo) {
            val id = System.identityHashCode(node)
            if (seenIds.add(id)) {
                result.add(node)
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    walk(child)
                }
            }
        }
        walk(root)
        return result
    }

    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        if (node == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        try {
            @Suppress("DEPRECATION")
            node.recycle()
        } catch (_: Exception) {
        }
    }

    private fun recycleAll(nodes: List<AccessibilityNodeInfo>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        for (n in nodes) {
            safeRecycle(n)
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

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null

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

        enum class ConnectionStatus {
            CONNECTED,
            OS_ENABLED_BINDING_PENDING,
            DISABLED_BY_ANDROID,
            OFF
        }

        fun reconcileState(context: Context, prefs: Prefs): ConnectionStatus {
            val osEnabled = isEnabled(context)
            val bound = instance != null
            return when {
                bound -> ConnectionStatus.CONNECTED
                osEnabled -> ConnectionStatus.OS_ENABLED_BINDING_PENDING
                prefs.screenControlEnabled -> ConnectionStatus.DISABLED_BY_ANDROID
                else -> ConnectionStatus.OFF
            }
        }

        private val diagLock = Any()
        private val diagHistory = ArrayDeque<String>()

        fun recordDiag(event: String, detail: String) {
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val line = "[$stamp] $event: $detail"
            synchronized(diagLock) {
                if (diagHistory.size >= 15) diagHistory.removeLast()
                diagHistory.addFirst(line)
            }
        }

        fun getDiagSummary(): String {
            synchronized(diagLock) {
                return if (diagHistory.isEmpty()) "No Accessibility lifecycle events yet"
                else diagHistory.take(5).joinToString(" | ")
            }
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            return try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            } catch (_: Exception) {
                false
            }
        }
    }
}
