package com.uacompanion.riko

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ReminderItem(
    val id: String,
    val text: String,
    val completed: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class RoutineItem(
    val id: String,
    val title: String,
    val steps: String
)

object ProfileDataHelper {

    fun parseReminders(rawJson: String): List<ReminderItem> {
        return try {
            val arr = JSONArray(rawJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val text = obj.optString("text", "").trim()
                    if (text.isNotBlank()) {
                        add(
                            ReminderItem(
                                id = obj.optString("id", UUID.randomUUID().toString()),
                                text = text,
                                completed = obj.optBoolean("completed", false),
                                createdAtMs = obj.optLong("createdAtMs", 0L)
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializeReminders(list: List<ReminderItem>): String {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("text", item.text)
                    .put("completed", item.completed)
                    .put("createdAtMs", item.createdAtMs)
            )
        }
        return arr.toString()
    }

    fun parseRoutines(rawJson: String): List<RoutineItem> {
        return try {
            val arr = JSONArray(rawJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = obj.optString("title", "").trim()
                    val steps = obj.optString("steps", "").trim()
                    if (title.isNotBlank()) {
                        add(
                            RoutineItem(
                                id = obj.optString("id", UUID.randomUUID().toString()),
                                title = title,
                                steps = steps.ifBlank { "check_emails -> summary" }
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializeRoutines(list: List<RoutineItem>): String {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("steps", item.steps)
            )
        }
        return arr.toString()
    }
}

class ProfileDataManager(private val prefs: Prefs) {

    fun getReminders(): List<ReminderItem> = ProfileDataHelper.parseReminders(prefs.remindersJson)

    fun addReminder(text: String): ReminderItem? {
        val clean = text.trim()
        if (clean.isBlank()) return null
        val list = getReminders().toMutableList()
        val item = ReminderItem(id = UUID.randomUUID().toString(), text = clean)
        list.add(0, item)
        prefs.remindersJson = ProfileDataHelper.serializeReminders(list)
        return item
    }

    fun completeMatchingReminder(query: String): Int {
        val q = query.trim().lowercase()
        val list = getReminders().map {
            if (q.isBlank() || it.text.lowercase().contains(q)) it.copy(completed = true) else it
        }
        prefs.remindersJson = ProfileDataHelper.serializeReminders(list)
        return list.count { it.completed && (q.isBlank() || it.text.lowercase().contains(q)) }
    }

    fun removeMatchingReminder(query: String): Int {
        val q = query.trim().lowercase()
        val cur = getReminders()
        val kept = cur.filterNot { it.text.lowercase().contains(q) }
        prefs.remindersJson = ProfileDataHelper.serializeReminders(kept)
        return cur.size - kept.size
    }

    fun removeReminderById(id: String) {
        val kept = getReminders().filterNot { it.id == id }
        prefs.remindersJson = ProfileDataHelper.serializeReminders(kept)
    }

    fun getRoutines(): List<RoutineItem> = ProfileDataHelper.parseRoutines(prefs.routinesJson)

    fun addRoutine(title: String, steps: String): RoutineItem? {
        val t = title.trim()
        val s = steps.trim()
        if (t.isBlank()) return null
        val item = RoutineItem(
            id = UUID.randomUUID().toString(),
            title = t,
            steps = s.ifBlank { "weather -> web_search" }
        )
        val list = getRoutines().filterNot { it.title.equals(t, ignoreCase = true) }.toMutableList()
        list.add(item)
        prefs.routinesJson = ProfileDataHelper.serializeRoutines(list)
        return item
    }

    fun removeRoutineById(id: String) {
        val kept = getRoutines().filterNot { it.id == id }
        prefs.routinesJson = ProfileDataHelper.serializeRoutines(kept)
    }

    fun findRoutine(query: String): RoutineItem? {
        val q = query.trim()
        return getRoutines().firstOrNull {
            it.id.equals(q, ignoreCase = true) || it.title.contains(q, ignoreCase = true)
        }
    }
}
