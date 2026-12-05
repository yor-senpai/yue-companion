package com.uacompanion.riko

import android.app.PendingIntent
import android.content.Context
import android.util.Base64
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.tasks.await
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class GmailSummaryItem(
    val id: String,
    val from: String,
    val subject: String,
    val date: String,
    val snippet: String
)

sealed class GmailAuthOutcome {
    data class Authorized(val accessToken: String) : GmailAuthOutcome()
    data class NeedsConsent(val pendingIntent: PendingIntent) : GmailAuthOutcome()
    data class Failed(val message: String) : GmailAuthOutcome()
}

object GmailApiHelper {

    fun decodeBase64UrlText(encoded: String): String {
        if (encoded.isBlank()) return ""
        return try {
            val std = encoded.replace('-', '+').replace('_', '/')
            val pad = when (std.length % 4) {
                2 -> "$std=="
                3 -> "$std="
                else -> std
            }
            val bytes = Base64.decode(pad, Base64.DEFAULT)
            String(bytes, Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    fun encodeRfc2822RawEmail(to: String, subject: String, body: String): String {
        val raw = buildString {
            append("To: ").append(to.trim()).append("\r\n")
            append("Subject: ").append(subject.trim()).append("\r\n")
            append("Content-Type: text/plain; charset=\"UTF-8\"\r\n")
            append("\r\n")
            append(body)
        }
        return Base64.encodeToString(
            raw.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    fun extractHeader(headers: JSONArray?, name: String): String {
        if (headers == null) return ""
        for (i in 0 until headers.length()) {
            val h = headers.optJSONObject(i) ?: continue
            if (h.optString("name", "").equals(name, ignoreCase = true)) {
                return h.optString("value", "")
            }
        }
        return ""
    }

    fun extractPlainBody(payload: JSONObject?): String {
        if (payload == null) return ""
        val mime = payload.optString("mimeType", "")
        val directData = payload.optJSONObject("body")?.optString("data", "").orEmpty()
        if (mime.equals("text/plain", ignoreCase = true) && directData.isNotBlank()) {
            return decodeBase64UrlText(directData)
        }
        val parts = payload.optJSONArray("parts") ?: return decodeBase64UrlText(directData)
        for (i in 0 until parts.length()) {
            val sub = extractPlainBody(parts.optJSONObject(i))
            if (sub.isNotBlank()) return sub
        }
        return decodeBase64UrlText(directData)
    }
}

object GmailApiClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val GMAIL_SCOPES = listOf(
        Scope("https://www.googleapis.com/auth/gmail.readonly"),
        Scope("https://www.googleapis.com/auth/gmail.send")
    )

    suspend fun authorizeOrRefresh(context: Context, prefs: Prefs): GmailAuthOutcome {
        return try {
            val reqBuilder = AuthorizationRequest.builder().setRequestedScopes(GMAIL_SCOPES)
            val result = Identity.getAuthorizationClient(context)
                .authorize(reqBuilder.build())
                .await()

            if (result.hasResolution() && result.pendingIntent != null) {
                GmailAuthOutcome.NeedsConsent(result.pendingIntent!!)
            } else {
                val token = result.accessToken.orEmpty()
                if (token.isNotBlank()) {
                    prefs.gmailAccessToken = token
                    GmailAuthOutcome.Authorized(token)
                } else {
                    GmailAuthOutcome.Failed("No Gmail access token granted")
                }
            }
        } catch (e: Exception) {
            GmailAuthOutcome.Failed(e.message ?: "Gmail authorization failed")
        }
    }

    fun fetchInboxSummaries(
        accessToken: String,
        query: String = "",
        maxResults: Int = 8
    ): Result<List<GmailSummaryItem>> {
        return try {
            val count = maxResults.coerceIn(1, 15)
            val qParam = if (query.isNotBlank()) "&q=${URLEncoder.encode(query.trim(), "UTF-8")}" else ""
            val listUrl = "https://gmail.googleapis.com/gmail/v1/users/me/messages?maxResults=$count$qParam"
            val listReq = Request.Builder()
                .url(listUrl)
                .header("Authorization", "Bearer $accessToken")
                .build()

            val listResp = client.newCall(listReq).execute()
            val listBody = listResp.body?.string().orEmpty()
            if (!listResp.isSuccessful) {
                return Result.failure(IllegalStateException("Gmail HTTP ${listResp.code}: ${listBody.take(180)}"))
            }

            val msgArray = JSONObject(listBody).optJSONArray("messages")
                ?: return Result.success(emptyList())

            val summaries = mutableListOf<GmailSummaryItem>()
            for (i in 0 until msgArray.length()) {
                val id = msgArray.optJSONObject(i)?.optString("id", "").orEmpty()
                if (id.isBlank()) continue
                val metaUrl =
                    "https://gmail.googleapis.com/gmail/v1/users/me/messages/$id?format=metadata&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date"
                val metaReq = Request.Builder()
                    .url(metaUrl)
                    .header("Authorization", "Bearer $accessToken")
                    .build()
                client.newCall(metaReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val json = JSONObject(resp.body?.string().orEmpty())
                        val headers = json.optJSONObject("payload")?.optJSONArray("headers")
                        summaries.add(
                            GmailSummaryItem(
                                id = id,
                                from = GmailApiHelper.extractHeader(headers, "From").ifBlank { "Unknown" },
                                subject = GmailApiHelper.extractHeader(headers, "Subject").ifBlank { "(No Subject)" },
                                date = GmailApiHelper.extractHeader(headers, "Date"),
                                snippet = json.optString("snippet", "")
                            )
                        )
                    }
                }
            }
            Result.success(summaries)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun fetchEmailDetail(accessToken: String, messageId: String): Result<String> {
        return try {
            val url = "https://gmail.googleapis.com/gmail/v1/users/me/messages/$messageId?format=full"
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("Gmail HTTP ${resp.code}: ${raw.take(160)}"))
                }
                val json = JSONObject(raw)
                val payload = json.optJSONObject("payload")
                val headers = payload?.optJSONArray("headers")
                val from = GmailApiHelper.extractHeader(headers, "From")
                val subject = GmailApiHelper.extractHeader(headers, "Subject")
                val date = GmailApiHelper.extractHeader(headers, "Date")
                val body = GmailApiHelper.extractPlainBody(payload).ifBlank { json.optString("snippet", "") }
                Result.success(
                    buildString {
                        appendLine("From: $from")
                        appendLine("Subject: $subject")
                        appendLine("Date: $date")
                        appendLine()
                        append(body.take(2400))
                    }
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun sendEmail(accessToken: String, to: String, subject: String, body: String): Result<String> {
        return try {
            val encoded = GmailApiHelper.encodeRfc2822RawEmail(to, subject, body)
            val payload = JSONObject().put("raw", encoded).toString()
            val req = Request.Builder()
                .url("https://gmail.googleapis.com/gmail/v1/users/me/messages/send")
                .header("Authorization", "Bearer $accessToken")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    Result.success("Email sent via Gmail API to $to")
                } else {
                    Result.failure(IllegalStateException("Send HTTP ${resp.code}: ${txt.take(180)}"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
