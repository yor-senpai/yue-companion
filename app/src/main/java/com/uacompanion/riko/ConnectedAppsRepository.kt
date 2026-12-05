package com.uacompanion.riko

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class AppConnector(
    val id: String,
    val name: String,
    val url: String,
    val method: String = "POST",
    val bearerToken: String = "",
    val description: String = ""
)

object ConnectedAppsHelper {

    fun parseConnectors(rawJson: String): List<AppConnector> {
        if (rawJson.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(rawJson)
            val out = mutableListOf<AppConnector>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                val url = o.optString("url", "").trim()
                if (name.isNotBlank() && url.isNotBlank()) {
                    out.add(
                        AppConnector(
                            id = o.optString("id", UUID.randomUUID().toString()),
                            name = name,
                            url = url,
                            method = o.optString("method", "POST").uppercase(Locale.US),
                            bearerToken = o.optString("bearerToken", ""),
                            description = o.optString("description", "")
                        )
                    )
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializeConnectors(items: List<AppConnector>): String {
        val arr = JSONArray()
        for (c in items) {
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("url", c.url)
                    .put("method", c.method)
                    .put("bearerToken", c.bearerToken)
                    .put("description", c.description)
            )
        }
        return arr.toString()
    }
}

class ConnectedAppsRepository(private val prefs: Prefs) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun getAll(): List<AppConnector> = ConnectedAppsHelper.parseConnectors(prefs.connectedAppsJson)

    fun addOrUpdate(name: String, url: String, method: String, bearerToken: String, description: String): AppConnector {
        val existing = getAll().toMutableList()
        existing.removeAll { it.name.equals(name.trim(), ignoreCase = true) }
        val item = AppConnector(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            url = url.trim(),
            method = if (method.equals("GET", ignoreCase = true)) "GET" else "POST",
            bearerToken = bearerToken.trim(),
            description = description.trim()
        )
        existing.add(0, item)
        prefs.connectedAppsJson = ConnectedAppsHelper.serializeConnectors(existing)
        return item
    }

    fun removeByName(name: String): Boolean {
        val existing = getAll().toMutableList()
        val removed = existing.removeAll { it.name.equals(name.trim(), ignoreCase = true) }
        if (removed) {
            prefs.connectedAppsJson = ConnectedAppsHelper.serializeConnectors(existing)
        }
        return removed
    }

    fun findBestMatch(nameQuery: String): AppConnector? {
        val q = nameQuery.trim().lowercase(Locale.US)
        if (q.isBlank()) return null
        val list = getAll()
        return list.firstOrNull { it.name.equals(q, ignoreCase = true) }
            ?: list.firstOrNull { it.name.lowercase(Locale.US).contains(q) }
    }

    fun triggerConnector(connector: AppConnector, payloadJson: String): Result<String> {
        return try {
            val reqBuilder = Request.Builder().url(connector.url)
            if (connector.bearerToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${connector.bearerToken}")
            }
            if (connector.method == "GET") {
                reqBuilder.get()
            } else {
                val cleanBody = if (payloadJson.trim().startsWith("{") || payloadJson.trim().startsWith("[")) {
                    payloadJson.trim()
                } else {
                    JSONObject().put("input", payloadJson).put("source", "YueJarvis").toString()
                }
                reqBuilder.post(cleanBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                val respText = resp.body?.string().orEmpty().take(1500)
                if (resp.isSuccessful) {
                    Result.success("Connector '${connector.name}' succeeded (HTTP ${resp.code}): ${respText.ifBlank { "OK" }}")
                } else {
                    Result.failure(IllegalStateException("Connector '${connector.name}' failed HTTP ${resp.code}: $respText"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
