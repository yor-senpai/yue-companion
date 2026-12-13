package com.uacompanion.riko

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class InstalledAppInfo(
    val label: String,
    val packageName: String
)

data class AgentActionResult(
    val success: Boolean,
    val orbNodeKey: String,
    val badgeText: String,
    val toolResponse: String
)

object JarvisCommandHelper {

    private val APP_ALIASES = mapOf(
        "yt" to listOf("youtube"),
        "wa" to listOf("whatsapp"),
        "ig" to listOf("instagram"),
        "fb" to listOf("facebook"),
        "mail" to listOf("gmail", "email", "mail"),
        "browser" to listOf("chrome", "firefox", "brave", "browser", "samsung internet"),
        "music" to listOf("spotify", "yt music", "youtube music", "music"),
        "calc" to listOf("calculator"),
        "maps" to listOf("maps", "google maps"),
        "notes" to listOf("keep", "notes", "obsidian", "notion")
    )

    fun extractUserDisplayName(memories: List<MemoryEntry>, accountDisplayName: String?): String? {
        val identityMem = memories.firstOrNull {
            it.category == "identity" && it.content.contains("name is", ignoreCase = true)
        }
        if (identityMem != null) {
            val extracted = identityMem.content
                .substringAfter("name is", "")
                .trim()
                .trimEnd('.', '!', ',')
            if (extracted.isNotBlank()) return extracted
        }
        val acct = accountDisplayName?.trim().orEmpty()
        if (acct.isNotBlank()) return acct.substringBefore(' ')
        return null
    }

    fun greetingForHour(hourOfDay: Int, userName: String?): String {
        val period = when (hourOfDay) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            in 17..21 -> "Good evening"
            else -> "Late night ops"
        }
        val who = userName?.takeIf { it.isNotBlank() } ?: "Commander"
        return "$period, $who"
    }

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "https://www.google.com"
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    fun sanitizeNoteFilename(raw: String?): String {
        val cleaned = (raw ?: "yue_notes")
            .trim()
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trimStart('.', '_')
            .ifBlank { "yue_notes" }
        return if (cleaned.endsWith(".md", ignoreCase = true)) cleaned else "$cleaned.md"
    }

    fun bestMatchingApp(query: String, installed: List<InstalledAppInfo>): InstalledAppInfo? {
        val q = query.trim().lowercase(Locale.US)
        if (q.isBlank() || installed.isEmpty()) return null

        val expandedCandidates = buildList {
            add(q)
            APP_ALIASES[q]?.let { addAll(it) }
        }

        for (candidate in expandedCandidates) {
            installed.firstOrNull { it.label.equals(candidate, ignoreCase = true) }?.let { return it }
        }
        for (candidate in expandedCandidates) {
            installed.firstOrNull { it.label.lowercase(Locale.US).startsWith(candidate) }?.let { return it }
        }
        for (candidate in expandedCandidates) {
            installed.firstOrNull {
                it.label.lowercase(Locale.US).contains(candidate) ||
                    it.packageName.lowercase(Locale.US).contains(candidate)
            }?.let { return it }
        }
        return null
    }
}

class PhoneAgentExecutor(
    private val context: Context,
    private val prefs: Prefs,
    private val memoryRepository: MemoryRepository,
    private val connectedAppsRepository: ConnectedAppsRepository,
    private val commandHistoryStore: CommandHistoryStore? = null,
    private val musicExecutionEngine: MusicExecutionEngine = MusicExecutionEngine(context, prefs, commandHistoryStore),
    private val profileDataManager: ProfileDataManager = ProfileDataManager(prefs),
    private val safeFileManager: SafeFileManager = SafeFileManager(context, prefs),
    private val confirmSensitiveAction: ((summary: String) -> Boolean)? = null
) {

    @Volatile
    private var cachedLauncherApps: List<InstalledAppInfo> = emptyList()

    @Volatile
    private var cachedAppsAtMs: Long = 0L

    fun countLauncherApps(): Int = queryInstalledLauncherApps().size

    fun musicStatusSummary(): String = musicExecutionEngine.lastVerificationSummary

    fun playNextAlternative(newQuery: String = ""): AgentActionResult =
        musicExecutionEngine.playNextAlternative(newQuery)

    fun executeTool(name: String, args: JSONObject): AgentActionResult {
        val result = when (name) {
            "open_app" -> handleOpenApp(args.optString("app_name", ""))
            "list_installed_apps" -> handleListInstalledApps(args.optString("filter", ""))
            "read_screen" -> handleReadScreen()
            "analyze_screen_vision" -> ScreenCaptureManager.captureAndAnalyze(
                context = context,
                prefs = prefs,
                question = args.optString("question", "")
            )
            "tap_screen_element" -> handleTapElement(args.optString("target", ""))
            "tap_coordinates" -> handleTapCoordinates(args.optInt("x", 0), args.optInt("y", 0))
            "type_text_on_screen" -> handleTypeOnScreen(
                text = args.optString("text", ""),
                fieldHint = args.optString("field_hint", "")
            )
            "scroll_screen" -> handleScrollScreen(args.optString("direction", "down"))
            "press_system_button" -> handleSystemButton(args.optString("action", "back"))
            "play_music" -> musicExecutionEngine.playMusic(
                query = args.optString("query", ""),
                title = args.optString("title", ""),
                artist = args.optString("artist", ""),
                appPreference = args.optString("app_preference", "")
            )
            "control_music" -> musicExecutionEngine.controlMusic(
                command = args.optString("command", "status"),
                value = args.optInt("value", -1)
            )
            "check_emails" -> handleCheckEmails(
                query = args.optString("query", ""),
                maxResults = args.optInt("max_results", 8)
            )
            "read_email_detail" -> handleReadEmailDetail(args.optString("message_id", ""))
            "send_email" -> handleSendEmailGuarded(
                to = args.optString("to", ""),
                subject = args.optString("subject", ""),
                body = args.optString("body", "")
            )
            "read_recent_notifications" -> handleReadNotifications(args.optString("app_filter", ""))
            "list_connected_apps" -> handleListConnectedApps()
            "trigger_connected_app" -> handleTriggerConnectedApp(
                connectorName = args.optString("connector_name", ""),
                payloadJson = args.optString("payload_json", "{}")
            )
            "web_search" -> handleWebSearch(args.optString("query", ""))
            "open_url" -> handleOpenUrl(args.optString("url", ""))
            "set_alarm" -> handleSetAlarm(
                hour = args.optInt("hour", 8),
                minute = args.optInt("minute", 0),
                label = args.optString("label", "Yue Alarm")
            )
            "set_timer" -> handleSetTimer(
                seconds = args.optInt("seconds", 60),
                label = args.optString("label", "Yue Timer")
            )
            "draft_communication" -> handleDraftCommunication(
                channel = args.optString("channel", "share"),
                recipient = args.optString("recipient", ""),
                subject = args.optString("subject", ""),
                message = args.optString("message", "")
            )
            "manage_reminders" -> handleManageReminders(
                action = args.optString("action", "list"),
                text = args.optString("text", "")
            )
            "run_routine" -> handleRunRoutine(args.optString("routine_name", ""))
            "write_note_to_folder" -> handleWriteNote(
                filename = args.optString("filename", "yue_notes.md"),
                title = args.optString("title", ""),
                content = args.optString("content", ""),
                append = args.optBoolean("append", true)
            )
            "read_notes_from_folder" -> handleReadNotes(args.optString("filename", ""))
            "search_files" -> safeFileManager.searchFiles(
                query = args.optString("query", ""),
                directoryHint = args.optString("directory_hint", "")
            )
            "list_files" -> safeFileManager.listFiles(args.optString("directory_hint", ""))
            "rename_file" -> safeFileManager.renameFile(
                targetName = args.optString("target_name", ""),
                newName = args.optString("new_name", "")
            )
            "move_file" -> safeFileManager.moveFile(
                targetName = args.optString("target_name", ""),
                destinationFolder = args.optString("destination_folder", "")
            )
            "delete_file" -> safeFileManager.deleteFileConfirmed(
                targetName = args.optString("target_name", ""),
                confirmSensitiveAction = confirmSensitiveAction
            )
            "get_device_status" -> handleGetDeviceStatus()
            "copy_to_clipboard" -> handleCopyToClipboard(args.optString("text", ""))
            else -> AgentActionResult(false, "APPS", "Unknown tool: $name", "Unknown tool: $name")
        }
        prefs.appendActionLog(name, result.badgeText)
        return result
    }

    private fun handleSendEmailGuarded(to: String, subject: String, body: String): AgentActionResult {
        if (prefs.requireSensitiveConfirmation && confirmSensitiveAction != null) {
            val approved = confirmSensitiveAction.invoke("Send email to $to\nSubject: $subject")
            if (!approved) {
                return AgentActionResult(false, "COMM", "Cancelled", "User declined sending email.")
            }
        }
        return handleSendEmail(to, subject, body)
    }

    private fun handleManageReminders(action: String, text: String): AgentActionResult {
        return when (action.trim().lowercase(Locale.US)) {
            "add" -> {
                val added = profileDataManager.addReminder(text)
                    ?: return AgentActionResult(false, "NOTES", "Empty reminder", "Reminder text was empty.")
                AgentActionResult(true, "NOTES", "Reminder added", "Added reminder: ${added.text}")
            }
            "complete", "done" -> {
                val count = profileDataManager.completeMatchingReminder(text)
                AgentActionResult(count > 0, "NOTES", "Completed ($count)", "Marked $count reminder(s) completed.")
            }
            "remove", "delete" -> {
                val count = profileDataManager.removeMatchingReminder(text)
                AgentActionResult(count > 0, "NOTES", "Removed ($count)", "Removed $count reminder(s).")
            }
            else -> {
                val all = profileDataManager.getReminders()
                val msg = if (all.isEmpty()) "No reminders saved."
                else all.joinToString("\n") { "${if (it.completed) "[x]" else "[ ]"} ${it.text}" }
                AgentActionResult(true, "NOTES", "${all.size} reminders", msg)
            }
        }
    }

    private fun handleRunRoutine(routineName: String): AgentActionResult {
        val routine = profileDataManager.findRoutine(routineName)
            ?: return AgentActionResult(
                false,
                "BRAIN",
                "Routine not found",
                "No routine matching '$routineName'. Available: ${profileDataManager.getRoutines().joinToString { it.title }}"
            )
        return AgentActionResult(
            true,
            "BRAIN",
            "Routine: ${routine.title}",
            "Executing routine '${routine.title}' steps (${routine.steps}). Call matching tools step by step (e.g. web_search, check_emails, read_notes_from_folder) and summarize results for the user."
        )
    }

    // ── Autonomous Accessibility Screen Control ──

    private fun requireAccessibilityService(): YueAccessibilityService? {
        return YueAccessibilityService.instance
    }

    private fun missingAccessibilityResult(): AgentActionResult {
        val osEnabled = YueAccessibilityService.isEnabled(context)
        val msg = if (osEnabled) {
            "Screen Control permission is granted in Settings, but Android Accessibility binding is not active yet. Open Settings -> Screen Control -> Open Settings and re-enable 'Yue Screen Agent'."
        } else {
            "Screen Control Accessibility permission is disabled. Tell the user to open Settings -> Screen Control -> Open Settings and turn ON 'Yue Screen Agent'."
        }
        return AgentActionResult(false, "APPS", if (osEnabled) "Binding Pending" else "Accessibility Off", msg)
    }

    private fun isSensitiveTarget(target: String): Boolean {
        val t = target.lowercase(Locale.US)
        return listOf("pay", "purchase", "buy", "confirm", "delete", "transfer", "submit", "send")
            .any { t.contains(it) }
    }

    private fun handleReadScreen(): AgentActionResult {
        val svc = requireAccessibilityService() ?: return missingAccessibilityResult()
        YueAccessibilityService.notifyStep("Reading visible UI")
        val summary = svc.inspectScreenSummary()
        return AgentActionResult(true, "APPS", "Inspected Screen", summary)
    }

    private fun handleTapElement(target: String): AgentActionResult {
        val svc = requireAccessibilityService() ?: return missingAccessibilityResult()
        if (prefs.requireSensitiveConfirmation && isSensitiveTarget(target) && confirmSensitiveAction != null) {
            val approved = confirmSensitiveAction.invoke("Allow Yue to tap sensitive control: \"$target\"?")
            if (!approved) {
                return AgentActionResult(false, "APPS", "Blocked tap", "User declined tapping '$target'.")
            }
        }
        YueAccessibilityService.notifyStep("Tap: $target")
        val (ok, msg) = svc.clickByTarget(target)
        return AgentActionResult(ok, "APPS", if (ok) "Tapped $target" else "Tap failed", msg)
    }

    private fun handleTapCoordinates(x: Int, y: Int): AgentActionResult {
        val svc = requireAccessibilityService() ?: return missingAccessibilityResult()
        YueAccessibilityService.notifyStep("Tap ($x,$y)")
        val ok = svc.tapAt(x.toFloat(), y.toFloat())
        return AgentActionResult(ok, "APPS", "Tapped ($x,$y)", if (ok) "Tapped ($x,$y)." else "Gesture rejected.")
    }

    private fun handleTypeOnScreen(text: String, fieldHint: String): AgentActionResult {
        val svc = requireAccessibilityService() ?: return missingAccessibilityResult()
        YueAccessibilityService.notifyStep("Typing text")
        val (ok, msg) = svc.typeIntoField(fieldHint, text)
        return AgentActionResult(ok, "APPS", if (ok) "Typed text" else "Type failed", msg)
    }

    private fun handleScrollScreen(direction: String): AgentActionResult {
        val svc = requireAccessibilityService() ?: return missingAccessibilityResult()
        YueAccessibilityService.notifyStep("Scrolling $direction")
        val (ok, msg) = svc.scrollScreen(direction)
        return AgentActionResult(ok, "APPS", "Scroll $direction", msg)
    }

    private fun handleSystemButton(action: String): AgentActionResult {
        val svc = requireAccessibilityService() ?: return missingAccessibilityResult()
        YueAccessibilityService.notifyStep("Nav: $action")
        val (ok, msg) = svc.performSystemAction(action)
        return AgentActionResult(ok, "APPS", "Nav: $action", msg)
    }

    // ── Gmail & Notifications Agent ──

    private fun handleCheckEmails(query: String, maxResults: Int): AgentActionResult {
        val token = prefs.gmailAccessToken
        if (token.isNotBlank()) {
            val res = GmailApiClient.fetchInboxSummaries(token, query, maxResults)
            if (res.isSuccess) {
                val list = res.getOrDefault(emptyList())
                if (list.isEmpty()) {
                    return AgentActionResult(true, "COMM", "Inbox empty", "No Gmail messages matched query '$query'.")
                }
                val formatted = list.joinToString("\n") { m ->
                    "ID=${m.id} | From: ${m.from} | Subject: ${m.subject} | Date: ${m.date}\nSnippet: ${m.snippet}"
                }
                return AgentActionResult(
                    true,
                    "COMM",
                    "Checked ${list.size} emails",
                    "Latest Gmail messages (${list.size}):\n$formatted"
                )
            }
        }

        // Fallback to NotificationListener email alerts if Gmail OAuth isn't authorized yet
        val notifEmails = (YueNotificationListener.getRecent("gmail", 10) +
            YueNotificationListener.getRecent("mail", 10)).distinctBy { it.timestampMs }
        if (notifEmails.isNotEmpty()) {
            val summary = YueNotificationListener.formatRecentSummary(notifEmails)
            return AgentActionResult(
                true,
                "COMM",
                "Checked ${notifEmails.size} mail alerts",
                "Gmail OAuth token not linked/expired, showing recent Email notifications:\n$summary"
            )
        }

        return AgentActionResult(
            false,
            "COMM",
            "Gmail not connected",
            "Gmail is not authorized yet and Notification Reader has no captured email alerts. Ask the user to tap 'Connect Apps' (top grid icon) and connect 'Gmail Inbox' or enable 'Notification Reader'."
        )
    }

    private fun handleReadEmailDetail(messageId: String): AgentActionResult {
        val token = prefs.gmailAccessToken
        if (token.isBlank()) {
            return AgentActionResult(false, "COMM", "Gmail not connected", "Connect Gmail in Connect Apps first.")
        }
        val res = GmailApiClient.fetchEmailDetail(token, messageId.trim())
        return if (res.isSuccess) {
            AgentActionResult(true, "COMM", "Read email", res.getOrDefault(""))
        } else {
            AgentActionResult(false, "COMM", "Email error", res.exceptionOrNull()?.message ?: "Failed reading email")
        }
    }

    private fun handleSendEmail(to: String, subject: String, body: String): AgentActionResult {
        val token = prefs.gmailAccessToken
        if (token.isNotBlank()) {
            val res = GmailApiClient.sendEmail(token, to, subject, body)
            if (res.isSuccess) {
                return AgentActionResult(true, "COMM", "Sent email", res.getOrDefault("Sent"))
            }
        }
        // Fallback safely to prefilled Android Email intent
        return handleDraftCommunication("email", to, subject, body)
    }

    private fun handleReadNotifications(appFilter: String): AgentActionResult {
        if (!YueNotificationListener.isEnabled(context)) {
            return AgentActionResult(
                false,
                "COMM",
                "Notif Reader Off",
                "Notification Reader is disabled. Tell user to tap 'Connect Apps' -> enable 'Notification Reader' in Android Settings."
            )
        }
        val items = YueNotificationListener.getRecent(appFilter, 12)
        val txt = YueNotificationListener.formatRecentSummary(items)
        return AgentActionResult(true, "COMM", "Read ${items.size} notifications", txt)
    }

    // ── Connected Apps & Webhook Automations (Hermes / n8n Hub) ──

    private fun handleListConnectedApps(): AgentActionResult {
        val acc = if (YueAccessibilityService.isEnabled(context)) "Enabled" else "Off"
        val notif = if (YueNotificationListener.isEnabled(context)) "Enabled" else "Off"
        val gmail = if (prefs.gmailAccessToken.isNotBlank()) "Authorized" else "Not Linked"
        val connectors = connectedAppsRepository.getAll()
        val msg = buildString {
            appendLine("Built-in Phone Integrations:")
            appendLine("- Screen Control Agent (Accessibility): $acc")
            appendLine("- Inbox & App Notifications: $notif")
            appendLine("- Gmail Inbox & Send API: $gmail")
            appendLine("Custom Webhook / Hermes / App Connectors (${connectors.size}):")
            if (connectors.isEmpty()) {
                append("- None added yet. User can add webhooks in Connect Apps.")
            } else {
                for (c in connectors) {
                    appendLine("- ${c.name} [${c.method}]: ${c.description.ifBlank { c.url }}")
                }
            }
        }
        return AgentActionResult(true, "BRAIN", "${connectors.size} connectors", msg)
    }

    private fun handleTriggerConnectedApp(connectorName: String, payloadJson: String): AgentActionResult {
        val match = connectedAppsRepository.findBestMatch(connectorName)
            ?: return AgentActionResult(
                false,
                "WEB",
                "Connector missing",
                "No connected app named '$connectorName'. Available: ${
                    connectedAppsRepository.getAll().joinToString { it.name }.ifBlank { "None" }
                }"
            )
        val res = connectedAppsRepository.triggerConnector(match, payloadJson)
        return if (res.isSuccess) {
            AgentActionResult(true, "WEB", "Ran ${match.name}", res.getOrDefault("Executed"))
        } else {
            AgentActionResult(false, "WEB", "${match.name} failed", res.exceptionOrNull()?.message ?: "Failed")
        }
    }

    // ── Installed App Launcher & Standard Phone Tools ──

    private fun queryInstalledLauncherApps(forceRefresh: Boolean = false): List<InstalledAppInfo> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedLauncherApps.isNotEmpty() && (now - cachedAppsAtMs) < 60_000L) {
            return cachedLauncherApps
        }
        return try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            resolved.mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                if (label.isBlank() || pkg == context.packageName) null
                else InstalledAppInfo(label = label, packageName = pkg)
            }.distinctBy { it.packageName }.sortedBy { it.label.lowercase(Locale.US) }.also { list ->
                cachedLauncherApps = list
                cachedAppsAtMs = now
            }
        } catch (_: Exception) {
            cachedLauncherApps
        }
    }

    private fun handleOpenApp(appName: String): AgentActionResult {
        val cleanName = appName.trim()
        if (cleanName.isBlank()) {
            return AgentActionResult(false, "APPS", "Missing app name", "Please provide an app_name to launch.")
        }
        var installed = queryInstalledLauncherApps()
        var match = JarvisCommandHelper.bestMatchingApp(cleanName, installed)
        if (match == null) {
            installed = queryInstalledLauncherApps(forceRefresh = true)
            match = JarvisCommandHelper.bestMatchingApp(cleanName, installed)
        }
        if (match == null) {
            return AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "App not found: $cleanName",
                toolResponse = "App '$cleanName' not found. Sample installed apps: " +
                    installed.take(15).joinToString { it.label }
            )
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(match.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return AgentActionResult(
                false,
                "APPS",
                "Cannot launch ${match.label}",
                "No launch activity exported for ${match.label}"
            )

        return try {
            context.startActivity(launchIntent)
            if (YueAccessibilityService.instance != null) {
                android.os.SystemClock.sleep(550L)
            }
            AgentActionResult(
                success = true,
                orbNodeKey = "APPS",
                badgeText = "Opened ${match.label}",
                toolResponse = "Launched ${match.label} (${match.packageName}) on user's phone. Call read_screen now to inspect what is visible before tapping or claiming task completion."
            )
        } catch (e: Exception) {
            AgentActionResult(false, "APPS", "Launch failed", "Failed to launch ${match.label}: ${e.message}")
        }
    }

    private fun handleListInstalledApps(filter: String): AgentActionResult {
        val apps = queryInstalledLauncherApps()
        val filtered = if (filter.isBlank()) {
            apps
        } else {
            apps.filter { it.label.contains(filter.trim(), ignoreCase = true) }
        }
        val listStr = filtered.take(35).joinToString { it.label }
        return AgentActionResult(
            success = true,
            orbNodeKey = "APPS",
            badgeText = "Scanned ${apps.size} apps",
            toolResponse = "Matching apps (${filtered.size} of ${apps.size}): $listStr"
        )
    }

    private fun handleWebSearch(query: String): AgentActionResult {
        val q = query.trim()
        if (q.isBlank()) {
            return AgentActionResult(false, "WEB", "Empty query", "Search query is empty.")
        }
        val encoded = URLEncoder.encode(q, "UTF-8")
        val url = "https://www.google.com/search?q=$encoded"
        return startViewUrlIntent(url, "WEB", "Search: $q", "Opened Google Search on phone for: $q")
    }

    private fun handleOpenUrl(url: String): AgentActionResult {
        val normalized = JarvisCommandHelper.normalizeUrl(url)
        return startViewUrlIntent(normalized, "WEB", "Opened URL", "Opened URL on phone: $normalized")
    }

    private fun startViewUrlIntent(
        url: String,
        nodeKey: String,
        badge: String,
        okMsg: String
    ): AgentActionResult {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentActionResult(true, nodeKey, badge, okMsg)
        } catch (e: Exception) {
            AgentActionResult(false, nodeKey, "Browser error", "Could not open URL: ${e.message}")
        }
    }

    private fun handleSetAlarm(hour: Int, minute: Int, label: String): AgentActionResult {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val formatted = String.format(Locale.US, "%02d:%02d", h, m)
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, h)
                putExtra(AlarmClock.EXTRA_MINUTES, m)
                putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Yue Alarm" })
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            AgentActionResult(true, "CLOCK", "Alarm $formatted", "Opened Android Clock to set alarm for $formatted ($label).")
        } catch (e: Exception) {
            AgentActionResult(false, "CLOCK", "Alarm failed", "Could not open alarm screen: ${e.message}")
        }
    }

    private fun handleSetTimer(seconds: Int, label: String): AgentActionResult {
        val secs = seconds.coerceIn(1, 86400)
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, secs)
                putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Yue Timer" })
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            AgentActionResult(true, "CLOCK", "Timer ${secs}s", "Started ${secs}s countdown timer screen ($label).")
        } catch (e: Exception) {
            AgentActionResult(false, "CLOCK", "Timer failed", "Could not start timer: ${e.message}")
        }
    }

    private fun handleDraftCommunication(
        channel: String,
        recipient: String,
        subject: String,
        message: String
    ): AgentActionResult {
        return try {
            when (channel.trim().lowercase(Locale.US)) {
                "dial", "call", "phone" -> {
                    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${recipient.trim()}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    AgentActionResult(true, "COMM", "Dialer ready", "Opened phone dialer for ${recipient.ifBlank { "number entry" }}.")
                }
                "sms", "text" -> {
                    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(recipient.trim())}")).apply {
                        putExtra("sms_body", message)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    AgentActionResult(true, "COMM", "SMS draft ready", "Opened SMS composer with drafted message.")
                }
                "email", "mail" -> {
                    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(recipient.trim())}")).apply {
                        putExtra(Intent.EXTRA_SUBJECT, subject)
                        putExtra(Intent.EXTRA_TEXT, message)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    AgentActionResult(true, "COMM", "Email draft ready", "Opened Email client with subject & drafted body.")
                }
                "whatsapp", "wa" -> {
                    val phoneDigits = recipient.filter { it.isDigit() }
                    val intent = if (phoneDigits.isNotBlank()) {
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://wa.me/$phoneDigits?text=${URLEncoder.encode(message, "UTF-8")}")
                        )
                    } else {
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            setPackage("com.whatsapp")
                            putExtra(Intent.EXTRA_TEXT, message)
                        }
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    AgentActionResult(true, "COMM", "WhatsApp draft", "Opened WhatsApp with prepared message.")
                }
                else -> {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
                        putExtra(Intent.EXTRA_TEXT, message)
                    }
                    val chooser = Intent.createChooser(shareIntent, "Share from Yue")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(chooser)
                    AgentActionResult(true, "COMM", "Share sheet opened", "Opened Android Share sheet with drafted text.")
                }
            }
        } catch (e: Exception) {
            AgentActionResult(false, "COMM", "Draft error", "Failed to open $channel: ${e.message}")
        }
    }

    private fun handleWriteNote(
        filename: String,
        title: String,
        content: String,
        append: Boolean
    ): AgentActionResult {
        if (content.isBlank()) {
            return AgentActionResult(false, "NOTES", "Empty note", "Content cannot be empty.")
        }
        val safeName = JarvisCommandHelper.sanitizeNoteFilename(filename)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val section = buildString {
            if (title.isNotBlank()) appendLine("## $title ($stamp)")
            else appendLine("### Entry ($stamp)")
            appendLine(content.trim())
            appendLine()
        }

        val uriStr = prefs.localMemoryFolderUri
        if (uriStr.isNotBlank()) {
            try {
                val tree = DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
                if (tree != null && tree.canWrite()) {
                    val target = tree.findFile(safeName)
                        ?: tree.createFile("text/markdown", safeName)
                    if (target != null) {
                        val existing = if (append) {
                            context.contentResolver.openInputStream(target.uri)?.use {
                                it.bufferedReader().readText()
                            } ?: ""
                        } else {
                            ""
                        }
                        val combined = if (existing.isBlank()) {
                            "# ${safeName.removeSuffix(".md")}\n\n$section"
                        } else {
                            "${existing.trimEnd()}\n\n$section"
                        }
                        context.contentResolver.openOutputStream(target.uri, "wt")?.use {
                            it.write(combined.toByteArray(Charsets.UTF_8))
                        }
                        return AgentActionResult(
                            true,
                            "NOTES",
                            "Saved $safeName",
                            "Saved note to user's SAF folder file '$safeName'."
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }

        return try {
            val notesDir = File(context.filesDir, "yue_notes").apply { mkdirs() }
            val file = File(notesDir, safeName)
            val existing = if (append && file.exists()) file.readText() else ""
            val combined = if (existing.isBlank()) {
                "# ${safeName.removeSuffix(".md")}\n\n$section"
            } else {
                "${existing.trimEnd()}\n\n$section"
            }
            file.writeText(combined)
            AgentActionResult(
                true,
                "NOTES",
                "Saved internal note",
                "No SAF folder selected; saved '$safeName' to Yue internal notes storage."
            )
        } catch (e: Exception) {
            AgentActionResult(false, "NOTES", "Note write failed", "Error writing note: ${e.message}")
        }
    }

    private fun handleReadNotes(filename: String): AgentActionResult {
        val targetName = filename.trim()
        val uriStr = prefs.localMemoryFolderUri
        if (uriStr.isNotBlank()) {
            try {
                val tree = DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
                if (tree != null) {
                    if (targetName.isBlank()) {
                        val files = tree.listFiles().mapNotNull { it.name }.take(20)
                        return AgentActionResult(
                            true,
                            "NOTES",
                            "Read folder (${files.size} files)",
                            "Files in selected Yue folder '${prefs.localMemoryFolderLabel}': ${files.joinToString()}"
                        )
                    } else {
                        val file = tree.findFile(targetName)
                            ?: tree.findFile(JarvisCommandHelper.sanitizeNoteFilename(targetName))
                        if (file != null) {
                            val text = context.contentResolver.openInputStream(file.uri)?.use {
                                it.bufferedReader().readText()
                            }?.take(2500) ?: ""
                            return AgentActionResult(
                                true,
                                "NOTES",
                                "Read ${file.name}",
                                "Contents of ${file.name}:\n$text"
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                return AgentActionResult(false, "NOTES", "Folder read error", "Failed reading folder: ${e.message}")
            }
        }

        val notesDir = File(context.filesDir, "yue_notes")
        val internalFiles = notesDir.listFiles()?.map { it.name }.orEmpty()
        if (targetName.isBlank()) {
            return AgentActionResult(
                true,
                "NOTES",
                "Listed ${internalFiles.size} notes",
                "Internal notes files: ${internalFiles.ifEmpty { listOf("None") }.joinToString()}. Brain memories: ${memoryRepository.listMemories().size}."
            )
        }
        val f = File(notesDir, JarvisCommandHelper.sanitizeNoteFilename(targetName))
        if (f.exists()) {
            return AgentActionResult(true, "NOTES", "Read ${f.name}", f.readText().take(2500))
        }
        return AgentActionResult(false, "NOTES", "File not found", "Could not find '$targetName' in SAF folder or internal notes.")
    }

    private fun handleGetDeviceStatus(): AgentActionResult {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val plugged = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) > 0

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val netCaps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val networkType = when {
            netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Cellular"
            netCaps != null -> "Online"
            else -> "Offline"
        }

        val now = SimpleDateFormat("EEE, dd MMM yyyy HH:mm", Locale.US).format(Date())
        val signedIn = FirebaseBackend.currentUser(context, prefs)?.email ?: "Guest"
        val folder = prefs.localMemoryFolderLabel.ifBlank { "Not configured" }
        val memCount = memoryRepository.listMemories().size
        val accState = if (YueAccessibilityService.isEnabled(context)) "Enabled" else "Off"
        val notifState = if (YueNotificationListener.isEnabled(context)) "Enabled" else "Off"
        val gmailState = if (prefs.gmailAccessToken.isNotBlank()) "Authorized" else "Not linked"

        val report = "Time: $now | Battery: $pct% (${if (plugged) "Charging" else "Discharging"}) | " +
            "Network: $networkType | Mode: ${prefs.agentMode.title} | Accessibility: $accState | " +
            "Notifications: $notifState | Gmail: $gmailState | Folder: $folder | Brain: $memCount | Account: $signedIn"

        return AgentActionResult(true, "BRAIN", "Battery $pct% • $networkType", report)
    }

    private fun handleCopyToClipboard(text: String): AgentActionResult {
        if (text.isBlank()) {
            return AgentActionResult(false, "COMM", "Nothing to copy", "Text to copy was blank.")
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Yue Jarvis Output", text))
        return AgentActionResult(true, "COMM", "Copied to clipboard", "Copied text to Android clipboard (${text.length} chars).")
    }
}
