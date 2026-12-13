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
    val updatedAtMs: Long = createdAtMs,
    val sessionId: String = "",
    val expiresAtMs: Long = 0L
)

object MemoryBrainHelper {

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "what", "when", "where", "how",
        "are", "you", "kya", "hai", "hain", "karo", "kholo", "batao", "mujhe", "main",
        "mera", "meri", "mere", "yue", "please", "aur", "ek", "nahi", "haan", "abhi"
    )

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
    private val RELATIONSHIP_REGEX = Regex(
        """\b((?:meri|my|mere)\s+(?:bandi|gf|girlfriend|bf|boyfriend|partner|crush|best\s*friend|dost|wife|husband)\b.{2,160}|(?:girlfriend|gf|bandi|bf|boyfriend)\s+(?:ka|ki)\s+(?:naam|name).{2,100})""",
        RegexOption.IGNORE_CASE
    )
    private val LIFE_DETAIL_REGEX = Regex(
        """\b((?:i live in|main\s+[a-z0-9 ]{2,25}\s+me\s+rehta|mujhe\s+.{3,70}\s+pasand\s+hai|my birthday is|mera birthday).{0,80})""",
        RegexOption.IGNORE_CASE
    )

    fun normalizeCategory(raw: String?): String {
        return when (raw?.trim()?.lowercase(Locale.US)) {
            "identity", "name", "user", "profile" -> "identity"
            "relationship", "gf", "girlfriend", "partner", "family", "friend" -> "relationship"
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

        RELATIONSHIP_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim()?.let { relFact ->
            found.add("relationship" to "User shared: ${relFact.trimEnd('.', ' ')}")
        }

        LIFE_DETAIL_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim()?.let { lifeFact ->
            found.add("preference" to lifeFact.trimEnd('.', ' '))
        }

        return found.distinctBy { it.second.lowercase(Locale.US) }
    }

    fun tokenizeForRelevance(text: String): Set<String> {
        return text.lowercase(Locale.US)
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .toSet()
    }

    fun scoreRelevance(entry: MemoryEntry, queryTokens: Set<String>, nowMs: Long): Int {
        if (entry.expiresAtMs in 1..nowMs) return -1
        if (queryTokens.isEmpty()) {
            return if (entry.category == "identity" || entry.category == "relationship") 50 else 5
        }
        val memTokens = tokenizeForRelevance(entry.content)
        val overlap = queryTokens.count { qt ->
            memTokens.any { mt -> mt == qt || mt.contains(qt) || qt.contains(mt) }
        }
        var score = overlap * 35
        if (entry.category == "preference" && (queryTokens.contains("like") || queryTokens.contains("prefer") || queryTokens.contains("pasand"))) {
            score += 20
        }
        if (entry.category == "work" && (queryTokens.contains("work") || queryTokens.contains("project") || queryTokens.contains("kaam"))) {
            score += 20
        }
        val ageHours = ((nowMs - entry.updatedAtMs).coerceAtLeast(0L) / 3_600_000L)
        if (overlap > 0 && ageHours < 24L) {
            score += 10
        }
        return score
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
                "relationship" to "## Relationships & Important People",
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
                line.startsWith("## Relationships") -> currentCat = "relationship"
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

    @Volatile
    var currentSessionId: String = "sess-${System.currentTimeMillis()}"
        private set

    init {
        loadFromPrefsCache()
        loadFromLocalFolderIfConfigured()
    }

    fun startNewSession(): String {
        val next = "sess-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(4)}"
        currentSessionId = next
        return next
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

    fun addOrUpdate(
        category: String,
        content: String,
        source: String,
        ttlMs: Long = 0L
    ): MemoryEntry {
        val cleanContent = content.trim().take(500)
        val normCat = MemoryBrainHelper.normalizeCategory(category)
        val now = System.currentTimeMillis()
        val expiresAt = if (ttlMs > 0L && normCat !in setOf("identity", "relationship")) now + ttlMs else 0L
        val entry: MemoryEntry

        synchronized(lock) {
            entries.removeAll { it.expiresAtMs in 1..now }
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
                    updatedAtMs = now,
                    sessionId = currentSessionId,
                    expiresAtMs = if (expiresAt > 0L) expiresAt else existing.expiresAtMs
                )
                entries.remove(existing)
                entries.add(0, updated)
                updated
            } else {
                val created = MemoryEntry(
                    id = UUID.randomUUID().toString(),
                    category = normCat,
                    content = cleanContent,
                    source = source,
                    createdAtMs = now,
                    updatedAtMs = now,
                    sessionId = currentSessionId,
                    expiresAtMs = expiresAt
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
        val cleanU = userText.trim()
        val cleanY = yueText.trim()
        val summary = buildString {
            if (cleanU.isNotBlank()) append("User: $cleanU\n")
            if (cleanY.isNotBlank()) append("Yue: $cleanY")
        }.trim()
        if (summary.isBlank()) return

        synchronized(lock) {
            try {
                val arr = try { JSONArray(prefs.recentConversationJson) } catch (_: Exception) { JSONArray() }
                val existing = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { existing.add(it) }
                }
                existing.add(
                    JSONObject()
                        .put("u", cleanU.take(320))
                        .put("y", cleanY.take(360))
                        .put("ts", System.currentTimeMillis())
                        .put("sid", currentSessionId)
                )
                val kept = existing.takeLast(36)
                val outArr = JSONArray()
                kept.forEach { outArr.put(it) }
                prefs.recentConversationJson = outArr.toString()
            } catch (_: Exception) {
            }
        }

        scope.launch {
            appendConversationToLocalFolder(summary)
            FirebaseBackend.logConversationToFirestore(context, prefs, summary)
        }
    }

    fun getRecentConversationPairs(limit: Int = 10, activeSessionOnly: Boolean = false): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            return try {
                val arr = JSONArray(prefs.recentConversationJson)
                val list = mutableListOf<Pair<String, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (activeSessionOnly) {
                        val sid = o.optString("sid", "")
                        val ts = o.optLong("ts", 0L)
                        val isSameSession = sid.isNotBlank() && sid == currentSessionId
                        val isFresh = ts > 0L && (now - ts) <= 20 * 60 * 1000L
                        if (!isSameSession || !isFresh) continue
                    }
                    val u = o.optString("u", "").trim()
                    val y = o.optString("y", "").trim()
                    if (u.isNotBlank() || y.isNotBlank()) list.add(u to y)
                }
                list.takeLast(limit)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun clearConversationHistory() {
        synchronized(lock) {
            prefs.recentConversationJson = "[]"
        }
        startNewSession()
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

    fun getRelevantMemories(currentQuery: String, maxTopicItems: Int = 8): Pair<List<MemoryEntry>, List<MemoryEntry>> {
        val now = System.currentTimeMillis()
        val allActive = getAll().filter { it.expiresAtMs == 0L || it.expiresAtMs > now }
        val core = allActive.filter { it.category == "identity" || it.category == "relationship" }.take(10)
        val qTokens = MemoryBrainHelper.tokenizeForRelevance(currentQuery)
        val topicPool = allActive.filter { it.category != "identity" && it.category != "relationship" }

        val relevant = if (qTokens.isEmpty()) {
            topicPool.filter { it.category == "preference" }.take(3)
        } else {
            topicPool
                .map { it to MemoryBrainHelper.scoreRelevance(it, qTokens, now) }
                .filter { (_, score) -> score >= 20 }
                .sortedByDescending { (_, score) -> score }
                .take(maxTopicItems)
                .map { (entry, _) -> entry }
        }
        return core to relevant
    }

    fun buildEnrichedSystemPrompt(
        basePrompt: String,
        commandHistoryStore: CommandHistoryStore? = null,
        currentUserQuery: String = ""
    ): String {
        val user = FirebaseBackend.currentUser(context, prefs)
        val (coreMemories, relevantMemories) = getRelevantMemories(currentUserQuery)
        val activeMode = prefs.agentMode
        val folderLabel = prefs.localMemoryFolderLabel.ifBlank { "Internal notes fallback" }
        val accState = if (YueAccessibilityService.instance != null) "Connected"
        else if (YueAccessibilityService.isEnabled(context)) "OS Enabled (Binding Pending)"
        else "Off"
        val notifState = if (YueNotificationListener.isEnabled(context)) "Enabled" else "Off"
        val screenReadState = if (ScreenCaptureManager.sessionState(prefs) == ScreenReadingSessionState.SESSION_ACTIVE) "Active" else "Off"
        val gmailState = if (prefs.gmailAccessToken.isNotBlank()) "Authorized" else "Not linked"
        val connectorCount = ConnectedAppsHelper.parseConnectors(prefs.connectedAppsJson).size
        val fullName = listOf(prefs.firstName, prefs.lastName).filter { it.isNotBlank() }.joinToString(" ")
        val alwaysMem = prefs.alwaysRememberedMemory
        val reminders = ProfileDataHelper.parseReminders(prefs.remindersJson).filter { !it.completed }.take(6)
        val routines = ProfileDataHelper.parseRoutines(prefs.routinesJson).take(5)
        val recentTurns = getRecentConversationPairs(limit = 6, activeSessionOnly = true)
        val cmdContext = commandHistoryStore?.buildLiveContextBlock().orEmpty()

        return buildString {
            append(basePrompt.trim())
            append("\n\n[ACTIVE AGENT MODE: ${activeMode.title}]")
            append("\n${activeMode.promptDirective}")
            append("\nNotes & Memory Folder: $folderLabel")
            append("\nPhone Agent Links: ScreenRead=$screenReadState | Accessibility=$accState | Notifications=$notifState | Gmail=$gmailState | Connectors=$connectorCount")
            append("\n\n[CURRENT TURN PRIORITY RULE]")
            append("\nAlways prioritize and answer the user's CURRENT message directly and independently. Never force unrelated past topics into a new question.")
            append("\n\n[CORE PROFILE & RELATIONSHIPS]")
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
            if (coreMemories.isNotEmpty()) {
                append("\nCore identity & relationship memories:")
                for (item in coreMemories) {
                    append("\n- [${item.category}] ${item.content}")
                }
            } else if (alwaysMem.isBlank()) {
                append("\nNo personal facts saved yet. Whenever the user mentions their name, girlfriend/partner, friends, family, or preferences, call save_memory immediately.")
            }
            if (relevantMemories.isNotEmpty()) {
                append("\n\n[RELEVANT MEMORIES FOR CURRENT TOPIC]")
                for (item in relevantMemories) {
                    append("\n- [${item.category}] ${item.content}")
                }
            }
            if (recentTurns.isNotEmpty()) {
                append("\n\n[ACTIVE SESSION RECENT TURNS ($currentSessionId)]")
                for ((u, y) in recentTurns) {
                    if (u.isNotBlank()) append("\nUser: $u")
                    if (y.isNotBlank()) append("\nYue: $y")
                }
            }
            if (cmdContext.isNotBlank()) {
                append("\n\n$cmdContext")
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
                                updatedAtMs = obj.optLong("updatedAtMs", createdMs),
                                sessionId = obj.optString("sessionId", ""),
                                expiresAtMs = obj.optLong("expiresAtMs", 0L)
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
                    .put("sessionId", e.sessionId)
                    .put("expiresAtMs", e.expiresAtMs)
            )
        }
        prefs.memoryJsonCache = arr.toString()
    }
}
