package com.uacompanion.riko

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class MemoryEntry(
    val id: String,
    val category: String,
    val content: String,
    val source: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs
)

object MemoryBrainHelper {

    private val NAME_EN_REGEX = Regex(
        """\b(?:my name is|call me|i am called|i'm)\s+([A-Za-z][A-Za-z0-9 _-]{1,28})""",
        RegexOption.IGNORE_CASE
    )
    private val NAME_HI_REGEX = Regex(
        """\b(?:mera naam|mujhko|mujhe)\s+([A-Za-z][A-Za-z0-9 _-]{1,24})\s+(?:hai|bulao|bolna)""",
        RegexOption.IGNORE_CASE
    )
    private val REMEMBER_REGEX = Regex(
        """(?:remember that|note that|save memory|yaad rakhna|save this)[:\s]+(.{5,180})""",
        RegexOption.IGNORE_CASE
    )
    private val WORK_REGEX = Regex(
        """\b(i work (?:as|on|in|with)\s+.{4,120}|i use\s+.{3,90}\s+(?:to work|daily|for coding|for work)|how i work[:\s]+.{4,140}|i usually\s+.{5,120})""",
        RegexOption.IGNORE_CASE
    )

    fun normalizeCategory(raw: String?): String {
        return when (raw?.trim()?.lowercase(Locale.US)) {
            "identity", "name", "user", "profile" -> "identity"
            "work", "workflow", "job", "tools" -> "work"
            "preference", "style", "likes" -> "preference"
            else -> "fact"
        }
    }

    fun extractCandidatesFromUtterance(text: String): List<Pair<String, String>> {
        val clean = text.trim()
        if (clean.length < 6) return emptyList()

        val found = mutableListOf<Pair<String, String>>()

        NAME_EN_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim()?.let { rawName ->
            val bad = setOf("talking", "fine", "good", "here", "ready", "happy", "sad", "tired", "busy")
            val firstWord = rawName.substringBefore(' ').lowercase(Locale.US)
            if (firstWord !in bad && rawName.length in 2..30) {
                found.add("identity" to "User's name is $rawName")
            }
        }

        NAME_HI_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim()?.let { rawName ->
            if (rawName.length in 2..28) {
                found.add("identity" to "User's name is $rawName")
            }
        }

        REMEMBER_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim()?.let { fact ->
            found.add("fact" to fact.trimEnd('.', ' '))
        }

        WORK_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim()?.let { workFact ->
            found.add("work" to workFact.trimEnd('.', ' '))
        }

        return found.distinctBy { it.second.lowercase(Locale.US) }
    }

    fun toMarkdown(entries: List<MemoryEntry>, accountLabel: String = ""): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        return buildString {
            appendLine("# Yue Companion Memory Brain")
            appendLine("Updated: $stamp")
            if (accountLabel.isNotBlank()) {
                appendLine("Account: $accountLabel")
            }
            appendLine()
            val sections = listOf(
                "identity" to "## Identity",
                "work" to "## How User Works & Projects",
                "preference" to "## Preferences",
                "fact" to "## General Remembered Facts"
            )
            for ((cat, heading) in sections) {
                val items = entries.filter { it.category == cat }
                if (items.isNotEmpty()) {
                    appendLine(heading)
                    for (item in items) {
                        appendLine("- [${item.id.take(8)}] ${item.content}")
                    }
                    appendLine()
                }
            }
        }
    }

    fun parseMarkdown(markdown: String): List<MemoryEntry> {
        val result = mutableListOf<MemoryEntry>()
        var currentCat = "fact"
        val lineRegex = Regex("""^-\s+\[([^\]]+)\]\s+(.+)$""")

        for (rawLine in markdown.lines()) {
            val line = rawLine.trim()
            when {
                line.startsWith("## Identity") -> currentCat = "identity"
                line.startsWith("## How User Works") -> currentCat = "work"
                line.startsWith("## Preferences") -> currentCat = "preference"
                line.startsWith("## General") -> currentCat = "fact"
                else -> {
                    val match = lineRegex.matchEntire(line)
                    val content = if (match != null) {
                        match.groupValues[2].trim()
                    } else if (line.startsWith("- ")) {
                        line.removePrefix("- ").trim()
                    } else {
                        ""
                    }
                    val id = match?.groupValues?.getOrNull(1)?.trim() ?: UUID.randomUUID().toString()
                    if (content.isNotBlank()) {
                        result.add(
                            MemoryEntry(
                                id = id,
                                category = currentCat,
                                content = content,
                                source = "file"
                            )
                        )
                    }
                }
            }
        }
        return result
    }
}

class MemoryRepository(
    private val context: Context,
    private val prefs: Prefs
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val entries = mutableListOf<MemoryEntry>()

    init {
        loadFromPrefsCache()
        loadFromLocalFolderIfConfigured()
    }

    fun isLocalFolderConfigured(): Boolean {
        val uriStr = prefs.localMemoryFolderUri
        if (uriStr.isBlank()) return false
        return try {
            val doc = DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
            doc != null && doc.exists() && doc.canWrite()
        } catch (_: Exception) {
            false
        }
    }

    fun isMemoryConfigured(): Boolean {
        return FirebaseBackend.currentUser(context, prefs) != null || isLocalFolderConfigured()
    }

    fun getAll(): List<MemoryEntry> {
        synchronized(lock) {
            return entries.sortedByDescending { it.updatedAtMs }
        }
    }

    fun count(): Int = synchronized(lock) { entries.size }

    fun addOrUpdate(category: String, content: String, source: String): MemoryEntry {
        val cleanContent = content.trim().take(500)
        val normCat = MemoryBrainHelper.normalizeCategory(category)
        val entry: MemoryEntry

        synchronized(lock) {
            val existing = entries.firstOrNull {
                it.content.equals(cleanContent, ignoreCase = true) ||
                    (normCat == "identity" &&
                        cleanContent.startsWith("User's name is ", ignoreCase = true) &&
                        it.content.startsWith("User's name is ", ignoreCase = true))
            }
            entry = if (existing != null) {
                val updated = existing.copy(
                    category = normCat,
                    content = cleanContent,
                    source = source,
                    updatedAtMs = System.currentTimeMillis()
                )
                entries.remove(existing)
                entries.add(0, updated)
                updated
            } else {
                val now = System.currentTimeMillis()
                val created = MemoryEntry(
                    id = UUID.randomUUID().toString(),
                    category = normCat,
                    content = cleanContent,
                    source = source,
                    createdAtMs = now,
                    updatedAtMs = now
                )
                entries.add(0, created)
                created
            }
            if (entries.size > 120) {
                entries.subList(120, entries.size).clear()
            }
            saveToPrefsCacheLocked()
        }

        syncEntryAndFilesAsync(entry)
        return entry
    }

    fun forgetMatching(query: String): Int {
        val q = query.trim().lowercase(Locale.US)
        if (q.isBlank()) return 0
        val removedIds: List<String>
        synchronized(lock) {
            val toRemove = entries.filter { it.content.lowercase(Locale.US).contains(q) }
            removedIds = toRemove.map { it.id }
            entries.removeAll(toRemove.toSet())
            saveToPrefsCacheLocked()
        }

        if (removedIds.isNotEmpty()) {
            scope.launch {
                for (id in removedIds) {
                    FirebaseBackend.deleteMemoryFromFirestore(context, prefs, id)
                }
                writeMarkdownToLocalFolderAndStorage()
            }
        }
        return removedIds.size
    }

    fun clearAll() {
        val oldIds: List<String>
        synchronized(lock) {
            oldIds = entries.map { it.id }
            entries.clear()
            saveToPrefsCacheLocked()
        }
        scope.launch {
            for (id in oldIds) {
                FirebaseBackend.deleteMemoryFromFirestore(context, prefs, id)
            }
            writeMarkdownToLocalFolderAndStorage()
        }
    }

    fun ingestUserUtterance(text: String, source: String): List<MemoryEntry> {
        val candidates = MemoryBrainHelper.extractCandidatesFromUtterance(text)
        return candidates.map { (cat, fact) -> addOrUpdate(cat, fact, source) }
    }

    fun logConversationTurn(userText: String, yueText: String) {
        val summary = buildString {
            if (userText.isNotBlank()) append("User: ${userText.trim()}\n")
            if (yueText.isNotBlank()) append("Yue: ${yueText.trim()}")
        }.trim()
        if (summary.isBlank()) return

        scope.launch {
            appendConversationToLocalFolder(summary)
            FirebaseBackend.logConversationToFirestore(context, prefs, summary)
        }
    }

    fun syncWithCloudAndFolder(onComplete: ((String) -> Unit)? = null) {
        scope.launch {
            val notes = mutableListOf<String>()
            val cloudResult = FirebaseBackend.fetchMemoriesFromFirestore(context, prefs)
            if (cloudResult.isSuccess) {
                val cloudList = cloudResult.getOrDefault(emptyList())
                val localOnlyToPush: List<MemoryEntry>
                synchronized(lock) {
                    val byId = entries.associateBy { it.id }.toMutableMap()
                    val byContent = entries.associateBy { it.content.lowercase(Locale.US) }.toMutableMap()
                    for (c in cloudList) {
                        val existing = byId[c.id] ?: byContent[c.content.lowercase(Locale.US)]
                        if (existing == null || c.updatedAtMs >= existing.updatedAtMs) {
                            if (existing != null) entries.remove(existing)
                            entries.add(c)
                        }
                    }
                    saveToPrefsCacheLocked()
                    val cloudIds = cloudList.map { it.id }.toSet()
                    localOnlyToPush = entries.filter { it.id !in cloudIds }
                }
                for (m in localOnlyToPush) {
                    FirebaseBackend.pushMemoryToFirestore(context, prefs, m)
                }
                notes.add("Firestore (${entries.size} memories)")
            }

            if (writeMarkdownToLocalFolderAndStorage()) {
                notes.add("Markdown synced")
            }

            val statusMsg = if (notes.isEmpty()) "Local cache (${entries.size} memories)" else notes.joinToString(" • ")
            prefs.lastCloudSyncStatus = statusMsg
            onComplete?.invoke(statusMsg)
        }
    }

    fun listMemories(): List<MemoryEntry> = getAll()

    fun buildEnrichedSystemPrompt(basePrompt: String): String {
        val user = FirebaseBackend.currentUser(context, prefs)
        val snapshot = getAll().take(35)
        val activeMode = prefs.agentMode
        val folderLabel = prefs.localMemoryFolderLabel.ifBlank { "Internal notes fallback" }
        val accState = if (YueAccessibilityService.isEnabled(context)) "Enabled" else "Off"
        val notifState = if (YueNotificationListener.isEnabled(context)) "Enabled" else "Off"
        val screenReadState = if (prefs.screenReadingEnabled && ScreenCaptureManager.hasConsent) "Enabled" else "Off"
        val gmailState = if (prefs.gmailAccessToken.isNotBlank()) "Authorized" else "Not linked"
        val connectorCount = ConnectedAppsHelper.parseConnectors(prefs.connectedAppsJson).size
        val fullName = listOf(prefs.firstName, prefs.lastName).filter { it.isNotBlank() }.joinToString(" ")
        val alwaysMem = prefs.alwaysRememberedMemory
        val reminders = ProfileDataHelper.parseReminders(prefs.remindersJson).filter { !it.completed }.take(8)
        val routines = ProfileDataHelper.parseRoutines(prefs.routinesJson).take(6)

        return buildString {
            append(basePrompt.trim())
            append("\n\n[ACTIVE AGENT MODE: ${activeMode.title}]")
            append("\n${activeMode.promptDirective}")
            append("\nNotes & Memory Folder: $folderLabel")
            append("\nPhone Agent Links: ScreenRead=$screenReadState | Accessibility=$accState | Notifications=$notifState | Gmail=$gmailState | Connectors=$connectorCount")
            append("\n\n[USER PROFILE & MEMORY]")
            if (fullName.isNotBlank()) {
                append("\nUser profile name: $fullName")
            }
            if (user != null) {
                val acctName = user.displayName ?: ""
                val email = user.email ?: ""
                if (acctName.isNotBlank() || email.isNotBlank()) {
                    append("\nSigned-in account: $acctName ($email)".trim())
                }
            }
            if (alwaysMem.isNotBlank()) {
                append("\nAlways remembered profile notes:\n$alwaysMem")
            }
            if (reminders.isNotEmpty()) {
                append("\nActive Reminders:")
                reminders.forEach { r -> append("\n- ${r.text}") }
            }
            if (routines.isNotEmpty()) {
                append("\nSaved Routines:")
                routines.forEach { rt -> append("\n- ${rt.title}: ${rt.steps}") }
            }
            if (snapshot.isNotEmpty()) {
                append("\nRemembered user facts & workflow:")
                for (item in snapshot) {
                    append("\n- [${item.category}] ${item.content}")
                }
            } else if (alwaysMem.isBlank()) {
                append("\nNo personal facts saved yet. When the user tells you their name, how they work, or asks you to remember anything, call save_memory immediately.")
            }
        }
    }

    private fun syncEntryAndFilesAsync(entry: MemoryEntry) {
        scope.launch {
            val cloudRes = FirebaseBackend.pushMemoryToFirestore(context, prefs, entry)
            writeMarkdownToLocalFolderAndStorage()
            val status = if (cloudRes.isSuccess) "Synced to Firebase + Local" else "Saved locally"
            prefs.lastCloudSyncStatus = status
        }
    }

    private fun writeMarkdownToLocalFolderAndStorage(): Boolean {
        val snapshot = getAll()
        val user = FirebaseBackend.currentUser(context, prefs)
        val acct = user?.let { "${it.displayName ?: ""} (${it.email ?: ""})".trim() } ?: ""
        val md = MemoryBrainHelper.toMarkdown(snapshot, acct)

        var ok = false
        val uriStr = prefs.localMemoryFolderUri
        if (uriStr.isNotBlank()) {
            try {
                val tree = DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
                if (tree != null && tree.canWrite()) {
                    val file = tree.findFile("yue_memory.md")
                        ?: tree.createFile("text/markdown", "yue_memory.md")
                    if (file != null) {
                        context.contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
                            out.write(md.toByteArray(Charsets.UTF_8))
                        }
                        ok = true
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (user != null) {
            scope.launch {
                FirebaseBackend.uploadMemoryMarkdownToStorage(context, prefs, md)
            }
            ok = true
        }
        return ok
    }

    private fun appendConversationToLocalFolder(summary: String) {
        val uriStr = prefs.localMemoryFolderUri
        if (uriStr.isBlank()) return
        try {
            val tree = DocumentFile.fromTreeUri(context, Uri.parse(uriStr)) ?: return
            if (!tree.canWrite()) return
            val file = tree.findFile("yue_conversations.md")
                ?: tree.createFile("text/markdown", "yue_conversations.md")
                ?: return
            val existing = context.contentResolver.openInputStream(file.uri)?.use {
                it.bufferedReader().readText()
            } ?: ""
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
            val appended = buildString {
                if (existing.isBlank()) {
                    appendLine("# Yue Conversation Log")
                    appendLine()
                } else {
                    append(existing.trimEnd())
                    appendLine()
                    appendLine()
                }
                appendLine("### $stamp")
                appendLine(summary)
            }
            // Keep conversation file bounded (<150 KB)
            val trimmed = if (appended.length > 140_000) appended.takeLast(120_000) else appended
            context.contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
                out.write(trimmed.toByteArray(Charsets.UTF_8))
            }
        } catch (_: Exception) {
        }
    }

    private fun loadFromLocalFolderIfConfigured() {
        val uriStr = prefs.localMemoryFolderUri
        if (uriStr.isBlank()) return
        try {
            val tree = DocumentFile.fromTreeUri(context, Uri.parse(uriStr)) ?: return
            val file = tree.findFile("yue_memory.md") ?: return
            val md = context.contentResolver.openInputStream(file.uri)?.use {
                it.bufferedReader().readText()
            } ?: return
            val parsed = MemoryBrainHelper.parseMarkdown(md)
            if (parsed.isNotEmpty()) {
                synchronized(lock) {
                    val existingContents = entries.map { it.content.lowercase(Locale.US) }.toMutableSet()
                    for (item in parsed) {
                        if (existingContents.add(item.content.lowercase(Locale.US))) {
                            entries.add(item)
                        }
                    }
                    saveToPrefsCacheLocked()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun loadFromPrefsCache() {
        synchronized(lock) {
            entries.clear()
            try {
                val arr = JSONArray(prefs.memoryJsonCache)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val content = obj.optString("content", "").trim()
                    if (content.isNotBlank()) {
                        val createdMs = obj.optLong("createdAtMs", obj.optLong("updatedAtMs", System.currentTimeMillis()))
                        entries.add(
                            MemoryEntry(
                                id = obj.optString("id", UUID.randomUUID().toString()),
                                category = obj.optString("category", "fact"),
                                content = content,
                                source = obj.optString("source", "local"),
                                createdAtMs = createdMs,
                                updatedAtMs = obj.optLong("updatedAtMs", createdMs)
                            )
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun saveToPrefsCacheLocked() {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("category", e.category)
                    .put("content", e.content)
                    .put("source", e.source)
                    .put("createdAtMs", e.createdAtMs)
                    .put("updatedAtMs", e.updatedAtMs)
            )
        }
        prefs.memoryJsonCache = arr.toString()
    }
}
