package com.uacompanion.riko

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

enum class WakeWordState(val label: String) {
    DISABLED("Off"),
    PREPARING_MODEL("Preparing ~37MB offline voice AI…"),
    MODEL_MISSING("Offline model missing (tap Prepare Model)"),
    PAUSED_FOR_LIVE("Paused (Live Voice active)"),
    LISTENING("Listening offline for 'Hey Yue'"),
    TRIGGERED("Wake word detected!"),
    ERROR("Wake listener error")
}

/**
 * Pure Kotlin phonetic matcher for Vosk offline wake-word transcripts.
 * Handles Indian-English pronunciations ("hey yue", "hey you", "hey yu", "ok yue", standalone "yue").
 */
object WakeWordMatcher {

    private val GREETING_TRIGGERS = listOf(
        "hey yue", "hey you", "hey yu", "hey hue", "hey yoo", "hey yea",
        "ok yue", "okay yue", "ok you", "okay you",
        "hi yue", "hi you", "hello yue", "hello you",
        "hey yaar", "aye yue"
    )

    private val EXACT_SINGLE_WORDS = setOf("yue", "yu", "yoo", "hue")

    fun extractRecognizedText(voskJson: String, isPartial: Boolean): String {
        if (voskJson.isBlank()) return ""
        return try {
            val obj = JSONObject(voskJson)
            val key = if (isPartial) "partial" else "text"
            obj.optString(key, "").trim().lowercase(Locale.US)
        } catch (_: Exception) {
            ""
        }
    }

    fun matchesWakePhrase(text: String, isFinalResult: Boolean): Boolean {
        val norm = text.trim()
            .lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (norm.isBlank() || norm == "[unk]" || norm == "unk") return false

        if (GREETING_TRIGGERS.any { norm.contains(it) }) {
            return true
        }
        val words = norm.split(' ').filter { it.isNotBlank() && it != "[unk]" && it != "unk" }
        if (words.isEmpty()) return false

        if (words.size <= 2 && words.any { it in EXACT_SINGLE_WORDS }) {
            return true
        }
        if (isFinalResult && words.size == 1 && (words[0] == "you" || words[0] == "yue")) {
            return true
        }
        return false
    }

    /**
     * Filters candidate wake words against the Vosk model's graph/words.txt lexicon
     * so out-of-vocabulary tokens never break Kaldi grammar decoding.
     */
    fun buildSafeGrammarJson(wordsTxtFile: File?): String? {
        if (wordsTxtFile == null || !wordsTxtFile.exists()) return null
        return try {
            val wanted = listOf(
                "hey", "ok", "okay", "hi", "hello",
                "yue", "yu", "you", "hue", "yoo", "yea", "yaar", "aye"
            )
            val vocab = HashSet<String>(wanted.size)
            wordsTxtFile.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val token = line.substringBefore(' ').trim().lowercase(Locale.US)
                    if (token in wanted) {
                        vocab.add(token)
                    }
                }
            }
            if (vocab.isEmpty()) return null
            val arr = JSONArray()
            for (phrase in GREETING_TRIGGERS) {
                val tokens = phrase.split(' ')
                if (tokens.all { it in vocab }) {
                    arr.put(phrase)
                }
            }
            for (single in listOf("yue", "yu", "you", "hue")) {
                if (single in vocab) arr.put(single)
            }
            arr.put("[unk]")
            if (arr.length() <= 1) null else arr.toString()
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Offline ~37MB Vosk wake-word detector ("Hey Yue" / "Yue") running continuously inside
 * YueAgentForegroundService so Yue responds even when minimized or closed in background.
 */
class WakeWordEngine(
    private val context: Context,
    private val onWakeDetected: (matchedPhrase: String) -> Unit,
    private val onStateChanged: (WakeWordState, String?) -> Unit = { _, _ -> }
) {
    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val enabled = AtomicBoolean(false)
    private val pausedForLive = AtomicBoolean(false)
    private val preparingModel = AtomicBoolean(false)
    private val workerLock = Any()

    private var workerThread: Thread? = null
    private var voskModel: Model? = null

    @Volatile
    var state: WakeWordState = WakeWordState.DISABLED
        private set

    @Volatile
    var statusDetail: String = "Off"
        private set

    private val downloadHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    fun modelDirectory(): File = File(appContext.filesDir, MODEL_DIR_NAME)

    fun isModelReady(): Boolean {
        val dir = modelDirectory()
        return dir.exists() && File(dir, "am/final.mdl").exists()
    }

    fun hasBundledAssetModel(): Boolean {
        return try {
            val list = appContext.assets.list(ASSET_MODEL_DIR)
            list != null && list.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    fun prepareModelAsync(onDone: (Boolean, String) -> Unit) {
        if (isModelReady()) {
            onDone(true, "Offline Hey Yue voice AI ready (~37MB)")
            return
        }
        if (!preparingModel.compareAndSet(false, true)) {
            onDone(false, "Already preparing voice AI model…")
            return
        }
        updateState(WakeWordState.PREPARING_MODEL, "Installing offline ~37MB Hey Yue voice AI…")
        Thread {
            try {
                if (hasBundledAssetModel()) {
                    copyAssetsFolder(ASSET_MODEL_DIR, modelDirectory())
                } else {
                    downloadAndExtractDefaultModel(modelDirectory())
                }
                val ok = isModelReady()
                if (ok) {
                    updateState(WakeWordState.LISTENING, "Offline Hey Yue voice AI installed")
                    onDone(true, "Offline Hey Yue voice AI installed (~37MB)")
                } else {
                    updateState(WakeWordState.MODEL_MISSING, "Model files incomplete")
                    onDone(false, "Failed to verify extracted wake model files")
                }
            } catch (e: Exception) {
                val msg = e.message ?: "Model setup failed"
                updateState(WakeWordState.ERROR, msg)
                onDone(false, msg)
            } finally {
                preparingModel.set(false)
            }
        }.start()
    }

    fun startListening() {
        enabled.set(true)
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            updateState(WakeWordState.ERROR, "Microphone permission required")
            return
        }
        pausedForLive.set(false)
        if (running.get()) return

        if (!isModelReady()) {
            prepareModelAsync { ok, _ ->
                if (ok && enabled.get() && !pausedForLive.get()) {
                    startWorkerInternal()
                }
            }
            return
        }
        startWorkerInternal()
    }

    fun pauseForLiveSession() {
        pausedForLive.set(true)
        stopWorkerAsync()
        if (enabled.get()) {
            updateState(WakeWordState.PAUSED_FOR_LIVE, "Paused while Gemini Live mic is active")
        }
    }

    fun resumeAfterLiveSession() {
        if (!enabled.get()) return
        pausedForLive.set(false)
        startListening()
    }

    fun stopListening() {
        enabled.set(false)
        pausedForLive.set(false)
        updateState(WakeWordState.DISABLED, "Off")
        stopWorkerAsync(releaseModel = true)
    }

    private fun stopWorkerAsync(releaseModel: Boolean = false) {
        running.set(false)
        val oldThread: Thread?
        synchronized(workerLock) {
            oldThread = workerThread
            workerThread = null
        }
        oldThread?.interrupt()
        if (releaseModel) {
            Thread({
                try {
                    oldThread?.join(450L)
                } catch (_: Exception) {
                }
                synchronized(workerLock) {
                    if (!running.get() && !enabled.get()) {
                        try {
                            voskModel?.close()
                        } catch (_: Exception) {
                        }
                        voskModel = null
                    }
                }
            }, "yue-wake-cleanup").apply {
                isDaemon = true
                start()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startWorkerInternal() {
        if (!enabled.get() || pausedForLive.get()) return
        if (running.getAndSet(true)) return
        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var record: AudioRecord? = null
            var recognizer: Recognizer? = null
            try {
                val loadStartMs = System.currentTimeMillis()
                val modelDir = modelDirectory()
                val model = synchronized(workerLock) {
                    if (!enabled.get()) return@Thread
                    voskModel ?: Model(modelDir.absolutePath).also { voskModel = it }
                }
                val wordsFile = listOf(
                    File(modelDir, "graph/words.txt"),
                    File(modelDir, "words.txt")
                ).firstOrNull { it.exists() }
                val grammar = WakeWordMatcher.buildSafeGrammarJson(wordsFile)
                recognizer = if (grammar != null) {
                    Recognizer(model, SAMPLE_RATE.toFloat(), grammar)
                } else {
                    Recognizer(model, SAMPLE_RATE.toFloat())
                }

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)

                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release()
                    record = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    )
                }
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    if (enabled.get() && !pausedForLive.get()) {
                        updateState(WakeWordState.ERROR, "Unable to open background microphone")
                    }
                    running.set(false)
                    return@Thread
                }

                val activeRec = record
                activeRec.startRecording()
                updateState(WakeWordState.LISTENING, "Listening offline for 'Hey Yue'")
                PipelineMetricsTracker.recordStageLatency("wake_detect", System.currentTimeMillis() - loadStartMs)
                val buffer = ByteArray(4096)
                var lastTriggerMs = 0L

                while (running.get() && enabled.get() && !pausedForLive.get() && !Thread.currentThread().isInterrupted) {
                    val read = try {
                        activeRec.read(buffer, 0, buffer.size)
                    } catch (_: Exception) {
                        -1
                    }
                    if (!running.get() || !enabled.get() || pausedForLive.get()) break
                    if (read <= 0) continue

                    val isFinal = recognizer.acceptWaveForm(buffer, read)
                    val json = if (isFinal) recognizer.result else recognizer.partialResult
                    val phrase = WakeWordMatcher.extractRecognizedText(json, isPartial = !isFinal)
                    if (phrase.isNotBlank() && WakeWordMatcher.matchesWakePhrase(phrase, isFinal)) {
                        val now = System.currentTimeMillis()
                        if (now - lastTriggerMs > 2800L) {
                            lastTriggerMs = now
                            updateState(WakeWordState.TRIGGERED, "Heard '$phrase'")
                            running.set(false)
                            // Release AudioRecord BEFORE invoking wake handler so live VoiceSession gets mic cleanly
                            try {
                                activeRec.stop()
                                activeRec.release()
                            } catch (_: Exception) {
                            }
                            record = null
                            onWakeDetected(phrase)
                            return@Thread
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get() && enabled.get() && !pausedForLive.get()) {
                    updateState(WakeWordState.ERROR, e.message ?: "Wake recognizer stopped")
                }
            } finally {
                running.set(false)
                try {
                    record?.stop()
                } catch (_: Exception) {
                }
                try {
                    record?.release()
                } catch (_: Exception) {
                }
                try {
                    recognizer?.close()
                } catch (_: Exception) {
                }
            }
        }, "yue-wake-word")
        synchronized(workerLock) {
            workerThread = thread
        }
        thread.start()
    }

    private fun copyAssetsFolder(assetPath: String, destDir: File) {
        val entries = appContext.assets.list(assetPath) ?: return
        if (entries.isEmpty()) {
            destDir.parentFile?.mkdirs()
            appContext.assets.open(assetPath).use { input ->
                FileOutputStream(destDir).use { output -> input.copyTo(output) }
            }
            return
        }
        destDir.mkdirs()
        for (name in entries) {
            copyAssetsFolder("$assetPath/$name", File(destDir, name))
        }
    }

    private fun downloadAndExtractDefaultModel(destDir: File) {
        val tempZip = File(appContext.cacheDir, "vosk_en_in.zip")
        val req = Request.Builder().url(DEFAULT_MODEL_URL).get().build()
        downloadHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Download failed HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("Empty download response")
            body.byteStream().use { input ->
                FileOutputStream(tempZip).use { out -> input.copyTo(out) }
            }
        }
        if (destDir.exists()) destDir.deleteRecursively()
        destDir.mkdirs()

        ZipInputStream(BufferedInputStream(tempZip.inputStream())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val rel = entry.name.substringAfter('/', "")
                if (rel.isNotBlank()) {
                    val outFile = File(destDir, rel)
                    // Zip slip guard
                    if (outFile.canonicalPath.startsWith(destDir.canonicalPath + File.separator)) {
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { out -> zis.copyTo(out) }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        tempZip.delete()
    }

    private fun updateState(newState: WakeWordState, detail: String) {
        state = newState
        statusDetail = detail
        onStateChanged(newState, detail)
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val ASSET_MODEL_DIR = "vosk-model-yue"
        private const val MODEL_DIR_NAME = "vosk-model-yue"
        const val DEFAULT_MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
    }
}
