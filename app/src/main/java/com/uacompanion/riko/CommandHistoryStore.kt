package com.uacompanion.riko

import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent multi-turn Command History & Active Playback Context store.
 * Prevents Yue from forgetting what app/song she just attempted to open or play
 * when the user follows up with "abhi nahi khula", "dusra lagao", or "retry".
 */
class CommandHistoryStore(private val prefs: Prefs) {

    private val lock = Any()
    private val history = mutableListOf<CommandRecord>()

    @Volatile
    private var playbackContext: PlaybackSessionContext? = null

    init {
        loadFromPrefs()
    }

    fun record(entry: CommandRecord) {
        synchronized(lock) {
            history.removeAll { it.commandId == entry.commandId }
            entry.updatedAtMs = System.currentTimeMillis()
            history.add(0, entry)
            if (history.size > MAX_RECORDS) {
                history.subList(MAX_RECORDS, history.size).clear()
            }
            saveToPrefsLocked()
        }
    }

    fun getRecent(limit: Int = 10): List<CommandRecord> {
        synchronized(lock) {
            return history.take(limit)
        }
    }

    fun getLatestCommand(): CommandRecord? {
        synchronized(lock) {
            return history.firstOrNull()
        }
    }

    fun getLatestActionableCommand(): CommandRecord? {
        synchronized(lock) {
            return history.firstOrNull {
                it.actionName !in setOf(
                    "get_command_history",
                    "check_app_status",
                    "read_screen",
                    "get_device_status"
                )
            } ?: history.firstOrNull()
        }
    }

    fun savePlaybackContext(ctx: PlaybackSessionContext) {
        synchronized(lock) {
            playbackContext = ctx
            prefs.playbackSessionContextJson = ctx.toJson().toString()
        }
    }

    fun getPlaybackContext(): PlaybackSessionContext? {
        synchronized(lock) {
            return playbackContext
        }
    }

    fun buildLiveContextBlock(nowMs: Long = System.currentTimeMillis()): String {
        val recent = getRecent(5).filter { (nowMs - it.updatedAtMs) <= STALE_COMMAND_TTL_MS }
        val music = getPlaybackContext()?.takeIf { (nowMs - it.updatedAtMs) <= STALE_PLAYBACK_TTL_MS }
        if (recent.isEmpty() && music == null) return ""

        return buildString {
            appendLine("[RECENT COMMAND & EXECUTION CONTEXT]")
            if (music != null) {
                appendLine(
                    "Active/Last Media Request: query='${music.query}', title='${music.title}', " +
                        "app='${music.targetAppLabel}' (${music.targetPackage}), resultIndex=${music.selectedIndex}"
                )
                if (music.clickedLabels.isNotEmpty()) {
                    appendLine("Previously tried results: ${music.clickedLabels.joinToString(" | ")}")
                }
            }
            for (cmd in recent) {
                val targetInfo = cmd.targetApp.ifBlank { cmd.targetPackage }.ifBlank { cmd.query }
                appendLine(
                    "- [${cmd.status}] ${cmd.actionName}(${targetInfo.take(50)}) " +
                        "verify=${cmd.verificationStatus} -> ${cmd.result.take(120)}"
                )
            }
            appendLine(
                "FOLLOW-UP RULE: If the user says 'abhi nahi khula', 'didn't open', 'nahi chala', 'try again', " +
                    "use check_app_status or retry_last_command on the most recent command above instead of asking what didn't open. " +
                    "If the user says 'ye accha nahi lag raha', 'dusra lagao', 'change song', 'next one', use play_next_result!"
            )
        }.trim()
    }

    private fun loadFromPrefs() {
        synchronized(lock) {
            history.clear()
            try {
                val arr = JSONArray(prefs.commandHistoryJson)
                for (i in 0 until arr.length()) {
                    val rec = CommandRecord.fromJson(arr.optJSONObject(i) ?: continue) ?: continue
                    history.add(rec)
                }
            } catch (_: Exception) {
            }
            try {
                val rawMusic = prefs.playbackSessionContextJson
                if (rawMusic.isNotBlank()) {
                    playbackContext = PlaybackSessionContext.fromJson(JSONObject(rawMusic))
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun saveToPrefsLocked() {
        val arr = JSONArray()
        for (item in history) {
            arr.put(item.toJson())
        }
        prefs.commandHistoryJson = arr.toString()
    }

    companion object {
        private const val MAX_RECORDS = 20
        private const val STALE_COMMAND_TTL_MS = 12 * 60 * 1000L
        private const val STALE_PLAYBACK_TTL_MS = 30 * 60 * 1000L
    }
}
