package com.uacompanion.riko

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class CommandStatus {
    PENDING,
    RUNNING,
    WAITING_FOR_UI,
    VERIFYING,
    SUCCESS,
    FAILED,
    NEEDS_PERMISSION,
    NEEDS_CONFIRMATION
}

data class CommandStep(
    val name: String,
    val detail: String = "",
    val status: CommandStatus = CommandStatus.PENDING
)

data class CommandRecord(
    val commandId: String = "cmd-${UUID.randomUUID().toString().take(8)}",
    val intent: String,
    val actionName: String,
    var targetApp: String = "",
    var targetPackage: String = "",
    val query: String = "",
    val steps: MutableList<CommandStep> = mutableListOf(),
    var currentStep: String = "",
    var status: CommandStatus = CommandStatus.PENDING,
    var result: String = "",
    var verificationStatus: String = "UNVERIFIED",
    val argsJson: String = "{}",
    val createdAtMs: Long = System.currentTimeMillis(),
    var updatedAtMs: Long = createdAtMs
) {
    fun toJson(): JSONObject {
        val stepsArr = JSONArray()
        for (s in steps) {
            stepsArr.put(
                JSONObject()
                    .put("name", s.name)
                    .put("detail", s.detail)
                    .put("status", s.status.name)
            )
        }
        return JSONObject()
            .put("commandId", commandId)
            .put("intent", intent)
            .put("actionName", actionName)
            .put("targetApp", targetApp)
            .put("targetPackage", targetPackage)
            .put("query", query)
            .put("steps", stepsArr)
            .put("currentStep", currentStep)
            .put("status", status.name)
            .put("result", result)
            .put("verificationStatus", verificationStatus)
            .put("argsJson", argsJson)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): CommandRecord? {
            val action = obj.optString("actionName", "").trim()
            if (action.isBlank()) return null
            val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
            val parsedSteps = mutableListOf<CommandStep>()
            for (i in 0 until stepsArr.length()) {
                val s = stepsArr.optJSONObject(i) ?: continue
                val st = try {
                    CommandStatus.valueOf(s.optString("status", CommandStatus.PENDING.name))
                } catch (_: Exception) {
                    CommandStatus.PENDING
                }
                parsedSteps.add(
                    CommandStep(
                        name = s.optString("name", ""),
                        detail = s.optString("detail", ""),
                        status = st
                    )
                )
            }
            val status = try {
                CommandStatus.valueOf(obj.optString("status", CommandStatus.PENDING.name))
            } catch (_: Exception) {
                CommandStatus.PENDING
            }
            return CommandRecord(
                commandId = obj.optString("commandId", "cmd-0"),
                intent = obj.optString("intent", action),
                actionName = action,
                targetApp = obj.optString("targetApp", ""),
                targetPackage = obj.optString("targetPackage", ""),
                query = obj.optString("query", ""),
                steps = parsedSteps,
                currentStep = obj.optString("currentStep", ""),
                status = status,
                result = obj.optString("result", ""),
                verificationStatus = obj.optString("verificationStatus", "UNVERIFIED"),
                argsJson = obj.optString("argsJson", "{}"),
                createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis())
            )
        }
    }
}

data class PlaybackSessionContext(
    val query: String = "",
    val title: String = "",
    val artist: String = "",
    val targetAppLabel: String = "",
    val targetPackage: String = "",
    val selectedIndex: Int = 0,
    val clickedLabels: List<String> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject {
        val arr = JSONArray()
        clickedLabels.forEach { arr.put(it) }
        return JSONObject()
            .put("query", query)
            .put("title", title)
            .put("artist", artist)
            .put("targetAppLabel", targetAppLabel)
            .put("targetPackage", targetPackage)
            .put("selectedIndex", selectedIndex)
            .put("clickedLabels", arr)
            .put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject?): PlaybackSessionContext? {
            if (obj == null) return null
            val q = obj.optString("query", "").trim()
            val t = obj.optString("title", "").trim()
            if (q.isBlank() && t.isBlank()) return null
            val arr = obj.optJSONArray("clickedLabels") ?: JSONArray()
            val labels = buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotBlank()) add(s)
                }
            }
            return PlaybackSessionContext(
                query = q,
                title = t,
                artist = obj.optString("artist", ""),
                targetAppLabel = obj.optString("targetAppLabel", ""),
                targetPackage = obj.optString("targetPackage", ""),
                selectedIndex = obj.optInt("selectedIndex", 0),
                clickedLabels = labels,
                updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis())
            )
        }
    }
}
