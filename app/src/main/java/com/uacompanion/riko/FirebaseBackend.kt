package com.uacompanion.riko

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Date

data class ParsedGoogleServicesConfig(
    val projectId: String,
    val applicationId: String,
    val apiKey: String,
    val storageBucket: String,
    val webClientId: String
)

object FirebaseBackend {

    fun parseGoogleServicesJson(
        rawJson: String,
        targetPackage: String = "com.uacompanion.riko"
    ): ParsedGoogleServicesConfig? {
        return try {
            val root = JSONObject(rawJson)
            val projectInfo = root.optJSONObject("project_info") ?: return null
            val projectId = projectInfo.optString("project_id", "").trim()
            val storageBucket = projectInfo.optString("storage_bucket", "").trim()
            val clients = root.optJSONArray("client") ?: return null
            if (clients.length() == 0) return null

            var chosenClient: JSONObject? = null
            for (i in 0 until clients.length()) {
                val c = clients.optJSONObject(i) ?: continue
                val pkg = c.optJSONObject("client_info")
                    ?.optJSONObject("android_client_info")
                    ?.optString("package_name", "")
                if (pkg == targetPackage) {
                    chosenClient = c
                    break
                }
                if (chosenClient == null) chosenClient = c
            }
            if (chosenClient == null) return null

            val appId = chosenClient.optJSONObject("client_info")
                ?.optString("mobilesdk_app_id", "")?.trim() ?: ""
            val apiKey = chosenClient.optJSONArray("api_key")
                ?.optJSONObject(0)
                ?.optString("current_key", "")?.trim() ?: ""

            var webClientId = ""
            val oauthClients = chosenClient.optJSONArray("oauth_client")
            if (oauthClients != null) {
                for (i in 0 until oauthClients.length()) {
                    val oc = oauthClients.optJSONObject(i) ?: continue
                    if (oc.optInt("client_type", 0) == 3) {
                        webClientId = oc.optString("client_id", "").trim()
                        break
                    }
                }
            }
            if (webClientId.isBlank()) {
                val extraClients = chosenClient.optJSONObject("services")
                    ?.optJSONObject("appinvite_service")
                    ?.optJSONArray("other_platform_oauth_client")
                if (extraClients != null) {
                    for (i in 0 until extraClients.length()) {
                        val oc = extraClients.optJSONObject(i) ?: continue
                        if (oc.optInt("client_type", 0) == 3) {
                            webClientId = oc.optString("client_id", "").trim()
                            break
                        }
                    }
                }
            }

            if (projectId.isBlank() || appId.isBlank() || apiKey.isBlank()) {
                return null
            }

            ParsedGoogleServicesConfig(
                projectId = projectId,
                applicationId = appId,
                apiKey = apiKey,
                storageBucket = storageBucket,
                webClientId = webClientId
            )
        } catch (_: Exception) {
            null
        }
    }

    fun ensureInitialized(context: Context, prefs: Prefs): Boolean {
        if (FirebaseApp.getApps(context).isNotEmpty()) {
            return true
        }
        val storedJson = prefs.firebaseConfigJson
        if (storedJson.isBlank()) return false

        val parsed = parseGoogleServicesJson(storedJson, context.packageName) ?: return false
        return try {
            val builder = FirebaseOptions.Builder()
                .setProjectId(parsed.projectId)
                .setApplicationId(parsed.applicationId)
                .setApiKey(parsed.apiKey)
            if (parsed.storageBucket.isNotBlank()) {
                builder.setStorageBucket(parsed.storageBucket)
            }
            FirebaseApp.initializeApp(context.applicationContext, builder.build())
            if (prefs.firebaseWebClientId.isBlank() && parsed.webClientId.isNotBlank()) {
                prefs.firebaseWebClientId = parsed.webClientId
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun resolveWebClientId(context: Context, prefs: Prefs): String {
        if (prefs.firebaseWebClientId.isNotBlank()) return prefs.firebaseWebClientId
        if (prefs.firebaseConfigJson.isNotBlank()) {
            val parsed = parseGoogleServicesJson(prefs.firebaseConfigJson, context.packageName)
            if (parsed != null && parsed.webClientId.isNotBlank()) {
                prefs.firebaseWebClientId = parsed.webClientId
                return parsed.webClientId
            }
        }
        val resId = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        return if (resId != 0) context.getString(resId) else ""
    }

    fun isConfigured(context: Context, prefs: Prefs): Boolean {
        return ensureInitialized(context, prefs)
    }

    fun currentUser(context: Context, prefs: Prefs): FirebaseUser? {
        if (!ensureInitialized(context, prefs)) return null
        return try {
            FirebaseAuth.getInstance().currentUser
        } catch (_: Exception) {
            null
        }
    }

    fun getAppSigningSha1(context: Context): String {
        return try {
            val pm = context.packageManager
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = info.signingInfo ?: return "Unavailable"
                if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
            }
            val cert = signatures?.firstOrNull() ?: return "Unavailable"
            val digest = MessageDigest.getInstance("SHA-1").digest(cert.toByteArray())
            digest.joinToString(":") { String.format("%02X", it) }
        } catch (_: Exception) {
            "Unavailable"
        }
    }

    suspend fun signInWithGoogle(activityContext: Context, prefs: Prefs): Result<FirebaseUser> {
        return withContext(Dispatchers.Main) {
            try {
                if (!ensureInitialized(activityContext, prefs)) {
                    return@withContext Result.failure(
                        IllegalStateException("Firebase is not configured yet. Import google-services.json first.")
                    )
                }
                val webClientId = resolveWebClientId(activityContext, prefs)
                if (webClientId.isBlank()) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "Google Web Client ID missing. Import google-services.json with Google Sign-In enabled or enter Web Client ID."
                        )
                    )
                }

                val credentialManager = CredentialManager.create(activityContext)
                val googleIdOption = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(webClientId)
                    .setAutoSelectEnabled(false)
                    .build()

                val request = GetCredentialRequest.Builder()
                    .addCredentialOption(googleIdOption)
                    .build()

                val response = credentialManager.getCredential(activityContext, request)
                val googleCredential = GoogleIdTokenCredential.createFrom(response.credential.data)
                val firebaseCred = GoogleAuthProvider.getCredential(googleCredential.idToken, null)
                val authResult = FirebaseAuth.getInstance().signInWithCredential(firebaseCred).await()
                val user = authResult.user
                    ?: return@withContext Result.failure(IllegalStateException("Google sign-in returned no user."))
                upsertUserProfile(user)
                Result.success(user)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun signUpWithEmail(
        context: Context,
        prefs: Prefs,
        email: String,
        password: String,
        displayName: String
    ): Result<FirebaseUser> {
        return withContext(Dispatchers.IO) {
            try {
                if (!ensureInitialized(context, prefs)) {
                    return@withContext Result.failure(
                        IllegalStateException("Firebase is not configured yet. Import google-services.json first.")
                    )
                }
                val result = FirebaseAuth.getInstance()
                    .createUserWithEmailAndPassword(email.trim(), password)
                    .await()
                val user = result.user
                    ?: return@withContext Result.failure(IllegalStateException("Account creation failed."))
                if (displayName.isNotBlank()) {
                    user.updateProfile(
                        UserProfileChangeRequest.Builder().setDisplayName(displayName.trim()).build()
                    ).await()
                }
                upsertUserProfile(user, preferredName = displayName.trim())
                Result.success(user)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun signInWithEmail(
        context: Context,
        prefs: Prefs,
        email: String,
        password: String
    ): Result<FirebaseUser> {
        return withContext(Dispatchers.IO) {
            try {
                if (!ensureInitialized(context, prefs)) {
                    return@withContext Result.failure(
                        IllegalStateException("Firebase is not configured yet.")
                    )
                }
                val result = FirebaseAuth.getInstance()
                    .signInWithEmailAndPassword(email.trim(), password)
                    .await()
                val user = result.user
                    ?: return@withContext Result.failure(IllegalStateException("Sign in returned no user."))
                upsertUserProfile(user)
                Result.success(user)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    fun signOut(context: Context, prefs: Prefs) {
        if (!ensureInitialized(context, prefs)) return
        try {
            FirebaseAuth.getInstance().signOut()
        } catch (_: Exception) {
        }
    }

    private suspend fun upsertUserProfile(user: FirebaseUser, preferredName: String = "") {
        val db = FirebaseFirestore.getInstance()
        val data = hashMapOf(
            "uid" to user.uid,
            "displayName" to (preferredName.ifBlank { user.displayName ?: "" }).take(100),
            "email" to (user.email ?: "").take(160),
            "updatedAt" to Timestamp.now()
        )
        db.collection("users").document(user.uid)
            .set(data, SetOptions.merge())
            .await()
    }

    suspend fun pushMemoryToFirestore(
        context: Context,
        prefs: Prefs,
        entry: MemoryEntry
    ): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                val user = currentUser(context, prefs)
                    ?: return@withContext Result.failure(IllegalStateException("Not signed in"))
                val db = FirebaseFirestore.getInstance()
                val doc = hashMapOf(
                    "id" to entry.id,
                    "uid" to user.uid,
                    "category" to entry.category.take(32),
                    "content" to entry.content.take(1000),
                    "source" to entry.source.take(32),
                    "createdAt" to Timestamp(Date(entry.createdAtMs)),
                    "updatedAt" to Timestamp(Date(entry.updatedAtMs))
                )
                db.collection("users")
                    .document(user.uid)
                    .collection("memories")
                    .document(entry.id)
                    .set(doc, SetOptions.merge())
                    .await()
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun deleteMemoryFromFirestore(
        context: Context,
        prefs: Prefs,
        memoryId: String
    ): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                val user = currentUser(context, prefs)
                    ?: return@withContext Result.failure(IllegalStateException("Not signed in"))
                FirebaseFirestore.getInstance()
                    .collection("users")
                    .document(user.uid)
                    .collection("memories")
                    .document(memoryId)
                    .delete()
                    .await()
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun fetchMemoriesFromFirestore(
        context: Context,
        prefs: Prefs
    ): Result<List<MemoryEntry>> {
        return withContext(Dispatchers.IO) {
            try {
                val user = currentUser(context, prefs)
                    ?: return@withContext Result.failure(IllegalStateException("Not signed in"))
                val snap = FirebaseFirestore.getInstance()
                    .collection("users")
                    .document(user.uid)
                    .collection("memories")
                    .orderBy("updatedAt", Query.Direction.DESCENDING)
                    .limit(100)
                    .get()
                    .await()

                val list = snap.documents.mapNotNull { doc ->
                    val id = doc.getString("id") ?: doc.id
                    val category = doc.getString("category") ?: "fact"
                    val content = doc.getString("content") ?: return@mapNotNull null
                    val source = doc.getString("source") ?: "cloud"
                    val updatedTs = doc.getTimestamp("updatedAt")?.toDate()?.time ?: System.currentTimeMillis()
                    val createdTs = doc.getTimestamp("createdAt")?.toDate()?.time ?: updatedTs
                    MemoryEntry(
                        id = id,
                        category = category,
                        content = content,
                        source = source,
                        createdAtMs = createdTs,
                        updatedAtMs = updatedTs
                    )
                }
                Result.success(list)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun logConversationToFirestore(
        context: Context,
        prefs: Prefs,
        summaryLine: String
    ) {
        withContext(Dispatchers.IO) {
            try {
                val user = currentUser(context, prefs) ?: return@withContext
                val sessionId = System.currentTimeMillis().toString()
                val doc = hashMapOf(
                    "id" to sessionId,
                    "uid" to user.uid,
                    "summary" to summaryLine.take(1500),
                    "createdAt" to Timestamp.now()
                )
                FirebaseFirestore.getInstance()
                    .collection("users")
                    .document(user.uid)
                    .collection("sessions")
                    .document(sessionId)
                    .set(doc)
                    .await()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun uploadMemoryMarkdownToStorage(
        context: Context,
        prefs: Prefs,
        markdown: String
    ): Result<String> {
        return withContext(Dispatchers.IO) {
            try {
                val user = currentUser(context, prefs)
                    ?: return@withContext Result.failure(IllegalStateException("Not signed in"))
                val storage = FirebaseStorage.getInstance()
                val ref = storage.reference.child("users/${user.uid}/memory/yue_memory.md")
                ref.putBytes(markdown.toByteArray(Charsets.UTF_8)).await()
                Result.success("users/${user.uid}/memory/yue_memory.md")
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun backupFileToStorage(
        context: Context,
        prefs: Prefs,
        localFile: File,
        remoteName: String
    ): Result<String> {
        return withContext(Dispatchers.IO) {
            try {
                val user = currentUser(context, prefs)
                    ?: return@withContext Result.failure(IllegalStateException("Not signed in"))
                if (!localFile.exists()) {
                    return@withContext Result.failure(IllegalStateException("File missing"))
                }
                val ref = FirebaseStorage.getInstance()
                    .reference
                    .child("users/${user.uid}/avatar/$remoteName")
                ref.putBytes(localFile.readBytes()).await()
                Result.success("users/${user.uid}/avatar/$remoteName")
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun deleteCurrentAccount(context: Context, prefs: Prefs): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                val user = currentUser(context, prefs)
                    ?: return@withContext Result.failure(IllegalStateException("Not signed in"))
                user.delete().await()
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
}
