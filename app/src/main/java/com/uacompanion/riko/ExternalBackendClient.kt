package com.uacompanion.riko

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class BackendHealthStatus(
    val configured: Boolean,
    val connected: Boolean,
    val label: String
)

/**
 * Optional modular external backend connector.
 * Android UI remains 100% independent when no external backend URL is set.
 */
object ExternalBackendClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    suspend fun checkHealth(prefs: Prefs): BackendHealthStatus = withContext(Dispatchers.IO) {
        val base = prefs.backendServerUrl.trim().trimEnd('/')
        if (base.isBlank()) {
            return@withContext BackendHealthStatus(
                configured = false,
                connected = false,
                label = "Direct Gemini Mode (No external server required)"
            )
        }
        val normalized = if (base.startsWith("http://") || base.startsWith("https://")) {
            base
        } else {
            "https://$base"
        }
        return@withContext try {
            val reqBuilder = Request.Builder().url("$normalized/health").get()
            if (prefs.backendAuthToken.isNotBlank()) {
                reqBuilder.addHeader("Authorization", "Bearer ${prefs.backendAuthToken}")
            }
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    BackendHealthStatus(true, true, "Connected ($normalized)")
                } else {
                    BackendHealthStatus(true, false, "Reachable HTTP ${resp.code} ($normalized)")
                }
            }
        } catch (e: Exception) {
            BackendHealthStatus(true, false, "Offline (${e.message ?: "unreachable"})")
        }
    }
}
