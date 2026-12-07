package com.uacompanion.riko

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

data class PcmAudioPacket(
    val bytes: ByteArray,
    val sampleRateHz: Int,
    val generation: Long
)

data class LipSyncFrame(
    val rms: Float = 0f,
    val aa: Float = 0f,
    val ih: Float = 0f,
    val ou: Float = 0f,
    val ee: Float = 0f,
    val oh: Float = 0f,
    val jaw: Float = 0f,
    val isSpeaking: Boolean = false
) {
    companion object {
        val SILENT = LipSyncFrame()
    }
}

data class AudioDiagnostics(
    val chunksReceived: Long = 0,
    val bytesReceived: Long = 0,
    val queueDepth: Int = 0,
    val queuedBytes: Int = 0,
    val queueOverflows: Long = 0,
    val bytesWritten: Long = 0,
    val partialWrites: Long = 0,
    val playbackInterruptions: Long = 0,
    val turnCompletions: Long = 0,
    val audioTrackErrors: Long = 0,
    val inputSampleRateHz: Int = 16000,
    val outputSampleRateHz: Int = 24000,
    val micChunksSent: Long = 0,
    val vadSpeechStarts: Long = 0,
    val vadSpeechEnds: Long = 0,
    val vadBargeIns: Long = 0,
    val noiseFloorRms: Float = 0.012f,
    val activeMicSource: String = "None",
    val audioFocusState: String = "Released",
    val isRecording: Boolean = false,
    val isMicMuted: Boolean = false,
    val isSpeakerMuted: Boolean = false,
    val isPlaying: Boolean = false
)

/**
 * Lightweight real-time PCM16 formant-proxy analyzer producing A/I/U/E/O + jaw weights
 * synchronized directly with AudioTrack playback chunks.
 */
object PcmLipSyncAnalyzer {
    fun analyze(pcmBytes: ByteArray, validLength: Int = pcmBytes.size, isSpeaking: Boolean = true): LipSyncFrame {
        if (!isSpeaking) return LipSyncFrame.SILENT
        val safeLen = min(validLength, pcmBytes.size)
        val sampleCount = safeLen / 2
        if (sampleCount < 4) return LipSyncFrame.SILENT

        var sumSq = 0.0
        var lowSumSq = 0.0
        var highSumSq = 0.0
        var zeroCrossings = 0
        var prevSample = 0.0
        var prevLow = 0.0

        var idx = 0
        var first = true
        while (idx + 1 < safeLen) {
            val lo = pcmBytes[idx].toInt() and 0xFF
            val hi = pcmBytes[idx + 1].toInt()
            val sample = ((hi shl 8) or lo) / 32768.0
            sumSq += sample * sample

            if (!first) {
                if ((sample >= 0 && prevSample < 0) || (sample < 0 && prevSample >= 0)) {
                    zeroCrossings++
                }
                val low = prevLow * 0.72 + sample * 0.28
                val high = sample - prevSample
                lowSumSq += low * low
                highSumSq += high * high
                prevLow = low
            } else {
                prevLow = sample * 0.28
                first = false
            }
            prevSample = sample
            idx += 2
        }

        val rms = min(1f, sqrt(sumSq / sampleCount).toFloat() * 2.1f)
        if (rms < 0.025f) return LipSyncFrame.SILENT

        val lowEnergy = sqrt(lowSumSq / sampleCount).toFloat()
        val highEnergy = sqrt(highSumSq / sampleCount).toFloat()
        val zcr = zeroCrossings.toFloat() / sampleCount.toFloat()
        val brightness = (highEnergy / (lowEnergy + 0.0001f)).coerceIn(0f, 3.0f) / 3.0f

        // Map spectral tilt + ZCR cleanly onto Japanese/VRM 5-vowel visemes + jaw
        val aa = (rms * (0.65f + (1f - abs(brightness - 0.42f)) * 0.45f)).coerceIn(0f, 1f)
        val oh = (rms * (1f - brightness) * 0.92f).coerceIn(0f, 0.9f)
        val ou = (rms * (1f - brightness * 1.15f).coerceAtLeast(0f) * 0.78f).coerceIn(0f, 0.85f)
        val ih = (rms * brightness * (0.6f + min(0.4f, zcr * 1.8f))).coerceIn(0f, 0.85f)
        val ee = (rms * (0.35f + brightness * 0.65f) * (1f - abs(zcr - 0.16f).coerceAtMost(0.5f))).coerceIn(0f, 0.8f)
        val jaw = (aa * 0.75f + oh * 0.45f + rms * 0.2f).coerceIn(0f, 1f)

        return LipSyncFrame(
            rms = rms,
            aa = aa,
            ih = ih,
            ou = ou,
            ee = ee,
            oh = oh,
            jaw = jaw,
            isSpeaking = true
        )
    }
}

enum class VadEvent {
    NONE,
    SPEECH_STARTED,
    SPEECH_ACTIVE,
    SPEECH_ENDED,
    BARGE_IN
}

data class VadStepResult(
    val event: VadEvent,
    val framesToSend: List<ByteArray>,
    val rms: Float,
    val noiseFloor: Float
)

/**
 * Pure Kotlin Voice Activity Detector with pre-roll ring buffering, adaptive noise floor,
 * echo-tail suppression during Yue playback, and explicit barge-in threshold.
 */
class VoiceActivityDetector(
    private val preRollCapacity: Int = DEFAULT_PRE_ROLL_FRAMES,
    private val onsetFramesRequired: Int = 2,
    private val silenceHangoverFrames: Int = DEFAULT_SILENCE_HANGOVER_FRAMES,
    private val bargeInFramesRequired: Int = 3
) {
    private val preRoll = ArrayDeque<ByteArray>()
    private var inSpeech = false
    private var onsetCounter = 0
    private var silenceCounter = 0
    private var bargeInCounter = 0
    private var adaptiveNoiseFloor = 0.012f
    private var yueStoppedAtMs = 0L
    private var wasYueSpeaking = false

    val currentNoiseFloor: Float get() = adaptiveNoiseFloor
    val isUserSpeaking: Boolean get() = inSpeech

    fun reset() {
        preRoll.clear()
        inSpeech = false
        onsetCounter = 0
        silenceCounter = 0
        bargeInCounter = 0
        adaptiveNoiseFloor = 0.012f
        yueStoppedAtMs = 0L
        wasYueSpeaking = false
    }

    fun processFrame(
        frameCopy: ByteArray,
        rms: Float,
        isYueSpeaking: Boolean,
        nowMs: Long
    ): VadStepResult {
        if (wasYueSpeaking && !isYueSpeaking) {
            yueStoppedAtMs = nowMs
        }
        wasYueSpeaking = isYueSpeaking

        val inEchoTail = !isYueSpeaking && yueStoppedAtMs > 0L && (nowMs - yueStoppedAtMs) < ECHO_TAIL_GUARD_MS

        if (isYueSpeaking || inEchoTail) {
            // While Yue speaks (or during short speaker reverberation tail), gate normal noise/bleed
            // and require strong sustained user voice to barge in.
            val bargeThreshold = maxOf(0.17f, adaptiveNoiseFloor * 4.8f)
            pushPreRoll(frameCopy)
            if (rms >= bargeThreshold) {
                bargeInCounter++
                if (bargeInCounter >= bargeInFramesRequired) {
                    inSpeech = true
                    onsetCounter = 0
                    silenceCounter = 0
                    bargeInCounter = 0
                    val burst = drainPreRoll()
                    return VadStepResult(VadEvent.BARGE_IN, burst, rms, adaptiveNoiseFloor)
                }
            } else {
                bargeInCounter = 0
            }
            if (inSpeech && !isYueSpeaking) {
                // Edge case if Yue started speaking while user had already stopped
                inSpeech = false
                silenceCounter = 0
            }
            return VadStepResult(VadEvent.NONE, emptyList(), rms, adaptiveNoiseFloor)
        }

        bargeInCounter = 0
        val onsetThreshold = maxOf(0.032f, adaptiveNoiseFloor * 2.35f)
        val continueThreshold = maxOf(0.022f, adaptiveNoiseFloor * 1.75f)

        if (!inSpeech) {
            // Update adaptive noise floor slowly only during silence
            if (rms < onsetThreshold) {
                adaptiveNoiseFloor = if (rms < adaptiveNoiseFloor) {
                    adaptiveNoiseFloor * 0.90f + rms * 0.10f
                } else {
                    (adaptiveNoiseFloor * 0.97f + rms * 0.03f).coerceAtMost(0.045f)
                }
            }

            pushPreRoll(frameCopy)
            if (rms >= onsetThreshold) {
                onsetCounter++
                if (onsetCounter >= onsetFramesRequired) {
                    inSpeech = true
                    onsetCounter = 0
                    silenceCounter = 0
                    val burst = drainPreRoll()
                    return VadStepResult(VadEvent.SPEECH_STARTED, burst, rms, adaptiveNoiseFloor)
                }
            } else {
                onsetCounter = 0
            }
            return VadStepResult(VadEvent.NONE, emptyList(), rms, adaptiveNoiseFloor)
        }

        // Currently in USER_SPEAKING
        if (rms >= continueThreshold) {
            silenceCounter = 0
            return VadStepResult(VadEvent.SPEECH_ACTIVE, listOf(frameCopy), rms, adaptiveNoiseFloor)
        } else {
            silenceCounter++
            if (silenceCounter >= silenceHangoverFrames) {
                inSpeech = false
                silenceCounter = 0
                onsetCounter = 0
                return VadStepResult(VadEvent.SPEECH_ENDED, listOf(frameCopy), rms, adaptiveNoiseFloor)
            }
            return VadStepResult(VadEvent.SPEECH_ACTIVE, listOf(frameCopy), rms, adaptiveNoiseFloor)
        }
    }

    private fun pushPreRoll(frame: ByteArray) {
        if (preRoll.size >= preRollCapacity) {
            preRoll.removeFirst()
        }
        preRoll.addLast(frame)
    }

    private fun drainPreRoll(): List<ByteArray> {
        val list = ArrayList<ByteArray>(preRoll.size)
        while (preRoll.isNotEmpty()) {
            list.add(preRoll.removeFirst())
        }
        return list
    }

    companion object {
        const val DEFAULT_PRE_ROLL_FRAMES = 8 // 8 * 40ms = 320ms
        const val DEFAULT_SILENCE_HANGOVER_FRAMES = 19 // 19 * 40ms = 760ms
        const val ECHO_TAIL_GUARD_MS = 180L
    }
}

/**
 * FIFO, backpressure-aware bounded PCM queue that preserves chunk order and
 * never silently drops normal speech chunks on bursts.
 */
class BoundedPcmQueue(
    private val maxBufferBytes: Int = DEFAULT_MAX_BUFFER_BYTES
) {
    private val lock = Object()
    private val queue = ArrayDeque<PcmAudioPacket>()
    private var totalBytes = 0
    private var closed = false
    private val generationCounter = AtomicLong(1L)

    fun currentGeneration(): Long = generationCounter.get()

    fun enqueue(bytes: ByteArray, sampleRateHz: Int, waitTimeoutMs: Long = 2000L): Boolean {
        if (bytes.isEmpty()) return true
        val deadline = System.currentTimeMillis() + waitTimeoutMs

        synchronized(lock) {
            val gen = generationCounter.get()
            while (!closed && totalBytes > 0 && totalBytes + bytes.size > maxBufferBytes) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    return false
                }
                try {
                    lock.wait(minOf(remaining, 100L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
                if (generationCounter.get() != gen) {
                    return false
                }
            }
            if (closed) return false

            queue.addLast(PcmAudioPacket(bytes, sampleRateHz, gen))
            totalBytes += bytes.size
            lock.notifyAll()
            return true
        }
    }

    fun take(timeoutMs: Long): PcmAudioPacket? {
        synchronized(lock) {
            if (queue.isEmpty() && !closed && timeoutMs > 0) {
                try {
                    lock.wait(timeoutMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            if (queue.isEmpty()) return null
            val pkt = queue.removeFirst()
            totalBytes = (totalBytes - pkt.bytes.size).coerceAtLeast(0)
            lock.notifyAll()
            return pkt
        }
    }

    fun interrupt(): Long {
        synchronized(lock) {
            val nextGen = generationCounter.incrementAndGet()
            queue.clear()
            totalBytes = 0
            lock.notifyAll()
            return nextGen
        }
    }

    fun reopen() {
        synchronized(lock) {
            closed = false
            lock.notifyAll()
        }
    }

    fun closeAndClear() {
        synchronized(lock) {
            closed = true
            generationCounter.incrementAndGet()
            queue.clear()
            totalBytes = 0
            lock.notifyAll()
        }
    }

    fun depth(): Int = synchronized(lock) { queue.size }

    fun bufferedBytes(): Int = synchronized(lock) { totalBytes }

    companion object {
        const val DEFAULT_MAX_BUFFER_BYTES = 4 * 1024 * 1024
    }
}

class AudioEngine(
    private val context: Context,
    private val onMicChunk: (ByteArray, Int) -> Unit,
    private val onUserSpeechStarted: () -> Unit = {},
    private val onUserSpeechEnded: () -> Unit = {},
    private val onBargeInDetected: () -> Unit = {},
    private val onLipSyncFrame: (LipSyncFrame) -> Unit = {},
    private val onSpeakingChanged: (Boolean) -> Unit,
    private val onMicLevel: (Float) -> Unit = {},
    private val onMicError: (String) -> Unit = {},
    private val onAudioFocusLost: (Boolean) -> Unit = {}
) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile
    private var hasAudioFocus = false
    @Volatile
    private var focusPausedBySystem = false
    @Volatile
    private var focusStateLabel = "Released"

    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var recordThread: Thread? = null

    private var audioTrack: AudioTrack? = null
    private var currentOutputRateHz = 24000
    private var playThread: Thread? = null
    private val playbackQueue = BoundedPcmQueue()
    private val trackLock = Any()
    private val recordLock = Any()
    private val focusLock = Any()

    private val isRecordingFlag = AtomicBoolean(false)
    private val isMicMutedFlag = AtomicBoolean(false)
    private val isSpeakerMutedFlag = AtomicBoolean(false)
    private val isPlayerRunningFlag = AtomicBoolean(false)
    private val lastSpeakingFlag = AtomicBoolean(false)
    private val turnCompleteFlag = AtomicBoolean(false)

    private val vad = VoiceActivityDetector()

    private val chunksReceived = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val queueOverflows = AtomicLong(0L)
    private val bytesWritten = AtomicLong(0L)
    private val partialWrites = AtomicLong(0L)
    private val playbackInterruptions = AtomicLong(0L)
    private val turnCompletions = AtomicLong(0L)
    private val audioTrackErrors = AtomicLong(0L)
    private val micChunksSent = AtomicLong(0L)
    private val vadSpeechStarts = AtomicLong(0L)
    private val vadSpeechEnds = AtomicLong(0L)
    private val vadBargeIns = AtomicLong(0L)
    private val activeOutputSampleRate = AtomicInteger(24000)
    @Volatile
    private var activeMicSourceName: String = "None"
    @Volatile
    private var hardwareAecActive: Boolean = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                focusPausedBySystem = false
                hasAudioFocus = true
                focusStateLabel = "Granted"
                synchronized(trackLock) {
                    try {
                        audioTrack?.setVolume(if (isSpeakerMutedFlag.get()) 0f else 1f)
                        if (isPlayerRunningFlag.get() && audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            audioTrack?.play()
                        }
                    } catch (_: Exception) {
                    }
                }
                onAudioFocusLost(false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                focusStateLabel = "Ducked"
                synchronized(trackLock) {
                    try {
                        audioTrack?.setVolume(if (isSpeakerMutedFlag.get()) 0f else 0.22f)
                    } catch (_: Exception) {
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focusPausedBySystem = true
                focusStateLabel = "Paused (Transient)"
                synchronized(trackLock) {
                    try {
                        audioTrack?.pause()
                    } catch (_: Exception) {
                    }
                }
                onAudioFocusLost(true)
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                focusPausedBySystem = true
                hasAudioFocus = false
                focusStateLabel = "Lost"
                onAudioFocusLost(false) // Let manager decide clean stop
            }
        }
    }

    fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        synchronized(focusLock) {
            if (hasAudioFocus) return true
            val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    focusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
            hasAudioFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            focusPausedBySystem = false
            focusStateLabel = if (hasAudioFocus) "Granted" else "Denied ($res)"
            return hasAudioFocus
        }
    }

    fun abandonAudioFocus() {
        val am = audioManager ?: return
        synchronized(focusLock) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                    audioFocusRequest = null
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(focusListener)
                }
            } catch (_: Exception) {
            }
            hasAudioFocus = false
            focusPausedBySystem = false
            focusStateLabel = "Released"
        }
    }

    fun setMicMuted(muted: Boolean) {
        isMicMutedFlag.set(muted)
        if (muted) {
            vad.reset()
            onMicLevel(0f)
        }
    }

    fun isMicMuted(): Boolean = isMicMutedFlag.get()

    fun setSpeakerMuted(muted: Boolean) {
        isSpeakerMutedFlag.set(muted)
        synchronized(trackLock) {
            try {
                audioTrack?.setVolume(if (muted) 0f else 1f)
            } catch (_: Exception) {
            }
        }
    }

    fun isSpeakerMuted(): Boolean = isSpeakerMutedFlag.get()

    fun startPlayback(sampleRateHz: Int = 24000) {
        if (isPlayerRunningFlag.get()) return
        playbackQueue.reopen()
        turnCompleteFlag.set(false)
        isPlayerRunningFlag.set(true)
        ensureAudioTrack(sampleRateHz)

        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var lastMouthUpdateMs = 0L
            var idleSinceMs = 0L

            while (isPlayerRunningFlag.get()) {
                val packet = playbackQueue.take(80L)
                if (packet == null) {
                    if (lastSpeakingFlag.get()) {
                        val now = System.currentTimeMillis()
                        if (idleSinceMs == 0L) {
                            idleSinceMs = now
                        } else {
                            val drainWaitMs = if (turnCompleteFlag.get()) 150L else 950L
                            if (now - idleSinceMs >= drainWaitMs) {
                                turnCompleteFlag.set(false)
                                lastSpeakingFlag.set(false)
                                globalYueOutputActive.set(false)
                                onLipSyncFrame(LipSyncFrame.SILENT)
                                onSpeakingChanged(false)
                                idleSinceMs = 0L
                            }
                        }
                    }
                    continue
                }

                idleSinceMs = 0L
                if (packet.generation != playbackQueue.currentGeneration()) {
                    continue
                }

                if (!lastSpeakingFlag.getAndSet(true)) {
                    globalYueOutputActive.set(true)
                    onSpeakingChanged(true)
                }

                writePacketFully(packet)

                val now = System.currentTimeMillis()
                if (now - lastMouthUpdateMs >= 33L) {
                    lastMouthUpdateMs = now
                    val lip = PcmLipSyncAnalyzer.analyze(packet.bytes, packet.bytes.size, isSpeaking = true)
                    onLipSyncFrame(lip)
                }
            }
        }, "yue-audio-play").apply { start() }
    }

    private fun ensureAudioTrack(sampleRateHz: Int): AudioTrack? {
        synchronized(trackLock) {
            if (audioTrack != null && currentOutputRateHz == sampleRateHz &&
                audioTrack?.state == AudioTrack.STATE_INITIALIZED
            ) {
                return audioTrack
            }

            releaseTrackInternal()
            currentOutputRateHz = sampleRateHz
            activeOutputSampleRate.set(sampleRateHz)

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                audioTrackErrors.incrementAndGet()
                return null
            }

            val bufferSize = maxOf(minBuf * 2, sampleRateHz * 2 / 3) // ~333ms smooth hardware ring
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRateHz)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Exception) {
                audioTrackErrors.incrementAndGet()
                return null
            }

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                audioTrackErrors.incrementAndGet()
                return null
            }

            track.setVolume(if (isSpeakerMutedFlag.get()) 0f else 1f)
            if (!focusPausedBySystem) {
                track.play()
            }
            audioTrack = track
            return track
        }
    }

    private fun writePacketFully(packet: PcmAudioPacket) {
        val data = packet.bytes
        var offset = 0
        var track = ensureAudioTrack(packet.sampleRateHz) ?: return
        var retriedAfterDeadObject = false

        while (offset < data.size &&
            isPlayerRunningFlag.get() &&
            packet.generation == playbackQueue.currentGeneration()
        ) {
            if (focusPausedBySystem) {
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                continue
            }

            val written = try {
                track.write(data, offset, data.size - offset, AudioTrack.WRITE_BLOCKING)
            } catch (_: Exception) {
                AudioTrack.ERROR_INVALID_OPERATION
            }

            if (written > 0) {
                offset += written
                bytesWritten.addAndGet(written.toLong())
                if (offset < data.size) {
                    partialWrites.incrementAndGet()
                }
            } else if (written == 0) {
                try {
                    Thread.sleep(5L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            } else {
                audioTrackErrors.incrementAndGet()
                if (!retriedAfterDeadObject &&
                    (written == AudioTrack.ERROR_DEAD_OBJECT || written == AudioTrack.ERROR_INVALID_OPERATION)
                ) {
                    retriedAfterDeadObject = true
                    synchronized(trackLock) { releaseTrackInternal() }
                    track = ensureAudioTrack(packet.sampleRateHz) ?: return
                } else {
                    return
                }
            }
        }
    }

    fun enqueuePcm(pcmBytes: ByteArray, sampleRateHz: Int = 24000) {
        if (pcmBytes.isEmpty()) return
        turnCompleteFlag.set(false)
        if (!isPlayerRunningFlag.get()) startPlayback(sampleRateHz)

        chunksReceived.incrementAndGet()
        bytesReceived.addAndGet(pcmBytes.size.toLong())

        val accepted = playbackQueue.enqueue(pcmBytes, sampleRateHz)
        if (!accepted && isPlayerRunningFlag.get()) {
            queueOverflows.incrementAndGet()
        }
    }

    fun markTurnComplete() {
        turnCompletions.incrementAndGet()
        turnCompleteFlag.set(true)
    }

    fun interruptPlayback() {
        playbackInterruptions.incrementAndGet()
        turnCompleteFlag.set(false)
        playbackQueue.interrupt()
        synchronized(trackLock) {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                if (!focusPausedBySystem) {
                    audioTrack?.play()
                }
            } catch (_: Exception) {
                audioTrackErrors.incrementAndGet()
            }
        }
        if (lastSpeakingFlag.getAndSet(false)) {
            globalYueOutputActive.set(false)
            onLipSyncFrame(LipSyncFrame.SILENT)
            onSpeakingChanged(false)
        }
    }

    fun stopPlayback() {
        isPlayerRunningFlag.set(false)
        turnCompleteFlag.set(false)
        playbackQueue.closeAndClear()
        playThread?.interrupt()
        playThread = null
        synchronized(trackLock) {
            releaseTrackInternal()
        }
        if (lastSpeakingFlag.getAndSet(false)) {
            globalYueOutputActive.set(false)
            onLipSyncFrame(LipSyncFrame.SILENT)
            onSpeakingChanged(false)
        }
    }

    private fun releaseTrackInternal() {
        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
    }

    @SuppressLint("MissingPermission")
    fun startRecording(): Boolean = synchronized(recordLock) {
        if (isRecordingFlag.get()) return true

        val record = openBestAudioRecord() ?: return false
        audioRecord = record
        vad.reset()
        isRecordingFlag.set(true)

        recordThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val frame = ByteArray(FRAME_BYTES) // 40ms @ 16kHz 16-bit mono
            var consecutiveErrors = 0
            var reopenRetries = 0

            while (isRecordingFlag.get()) {
                val activeRec = audioRecord ?: break
                val read = try {
                    activeRec.read(frame, 0, frame.size)
                } catch (_: Exception) {
                    AudioRecord.ERROR_INVALID_OPERATION
                }
                if (!isRecordingFlag.get()) break

                if (read > 0) {
                    consecutiveErrors = 0
                    reopenRetries = 0

                    if (isMicMutedFlag.get() || focusPausedBySystem) {
                        onMicLevel(0f)
                        continue
                    }

                    val copy = frame.copyOf(read)
                    val rms = computePcm16Rms(copy, read)
                    val yueSpeaking = lastSpeakingFlag.get()
                    if (!yueSpeaking) {
                        onMicLevel(rms)
                    }

                    val res = vad.processFrame(copy, rms, yueSpeaking, System.currentTimeMillis())
                    when (res.event) {
                        VadEvent.SPEECH_STARTED -> {
                            vadSpeechStarts.incrementAndGet()
                            onUserSpeechStarted()
                        }
                        VadEvent.BARGE_IN -> {
                            vadBargeIns.incrementAndGet()
                            onBargeInDetected()
                        }
                        VadEvent.SPEECH_ENDED -> {
                            vadSpeechEnds.incrementAndGet()
                            onUserSpeechEnded()
                        }
                        VadEvent.SPEECH_ACTIVE, VadEvent.NONE -> Unit
                    }

                    // Preserve V1 continuous PCM streaming when not echoing; gate only when Yue speaks without AEC
                    if (!yueSpeaking || hardwareAecActive) {
                        micChunksSent.incrementAndGet()
                        onMicChunk(copy, read)
                    } else {
                        when (res.event) {
                            VadEvent.SPEECH_STARTED, VadEvent.BARGE_IN -> {
                                for (pkt in res.framesToSend) {
                                    micChunksSent.incrementAndGet()
                                    onMicChunk(pkt, pkt.size)
                                }
                            }
                            VadEvent.SPEECH_ACTIVE, VadEvent.SPEECH_ENDED -> {
                                micChunksSent.incrementAndGet()
                                onMicChunk(copy, read)
                            }
                            VadEvent.NONE -> Unit
                        }
                    }
                } else if (read < 0) {
                    consecutiveErrors++
                    if (consecutiveErrors >= 6 && isRecordingFlag.get()) {
                        if (!focusPausedBySystem && reopenRetries < 2) {
                            reopenRetries++
                            consecutiveErrors = 0
                            try {
                                Thread.sleep(250L * reopenRetries)
                            } catch (_: InterruptedException) {
                                break
                            }
                            if (!isRecordingFlag.get()) break
                            val replacement = synchronized(recordLock) {
                                releaseRecorderObjectsOnly()
                                openBestAudioRecord()?.also { audioRecord = it }
                            }
                            if (replacement != null) continue
                        }
                        isRecordingFlag.set(false)
                        onMicError("Microphone read failed ($read)")
                        break
                    }
                    try {
                        Thread.sleep(25L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "yue-audio-rec").apply { start() }

        return true
    }

    @SuppressLint("MissingPermission")
    private fun openBestAudioRecord(): AudioRecord? {
        val sampleRate = INPUT_SAMPLE_RATE_HZ
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null

        val bufferSize = maxOf(minBuf * 2, 6400)
        val candidates = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMM",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOG",
            MediaRecorder.AudioSource.MIC to "MIC"
        )

        var chosenRecord: AudioRecord? = null
        var chosenLabel = "None"
        for ((src, label) in candidates) {
            val attempt = try {
                AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            } catch (_: Exception) {
                null
            }
            if (attempt != null && attempt.state == AudioRecord.STATE_INITIALIZED) {
                try {
                    attempt.startRecording()
                    if (attempt.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        chosenRecord = attempt
                        chosenLabel = label
                        break
                    } else {
                        attempt.release()
                    }
                } catch (_: Exception) {
                    try {
                        attempt.release()
                    } catch (_: Exception) {
                    }
                }
            } else {
                try {
                    attempt?.release()
                } catch (_: Exception) {
                }
            }
        }

        val record = chosenRecord ?: return null
        activeMicSourceName = chosenLabel
        hardwareAecActive = false
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                    enabled = true
                    hardwareAecActive = this.enabled
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        return record
    }

    private fun releaseRecorderObjectsOnly() {
        hardwareAecActive = false
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            aec?.release()
            ns?.release()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        aec = null
        ns = null
        audioRecord = null
    }

    fun stopRecording() = synchronized(recordLock) {
        if (!isRecordingFlag.getAndSet(false)) return
        vad.reset()
        recordThread?.interrupt()
        recordThread = null
        releaseRecorderObjectsOnly()
        activeMicSourceName = "None"
    }

    fun getDiagnostics(): AudioDiagnostics {
        return AudioDiagnostics(
            chunksReceived = chunksReceived.get(),
            bytesReceived = bytesReceived.get(),
            queueDepth = playbackQueue.depth(),
            queuedBytes = playbackQueue.bufferedBytes(),
            queueOverflows = queueOverflows.get(),
            bytesWritten = bytesWritten.get(),
            partialWrites = partialWrites.get(),
            playbackInterruptions = playbackInterruptions.get(),
            turnCompletions = turnCompletions.get(),
            audioTrackErrors = audioTrackErrors.get(),
            inputSampleRateHz = INPUT_SAMPLE_RATE_HZ,
            outputSampleRateHz = activeOutputSampleRate.get(),
            micChunksSent = micChunksSent.get(),
            vadSpeechStarts = vadSpeechStarts.get(),
            vadSpeechEnds = vadSpeechEnds.get(),
            vadBargeIns = vadBargeIns.get(),
            noiseFloorRms = vad.currentNoiseFloor,
            activeMicSource = activeMicSourceName,
            audioFocusState = focusStateLabel,
            isRecording = isRecordingFlag.get(),
            isMicMuted = isMicMutedFlag.get(),
            isSpeakerMuted = isSpeakerMutedFlag.get(),
            isPlaying = lastSpeakingFlag.get()
        )
    }

    fun release() {
        stopRecording()
        stopPlayback()
        abandonAudioFocus()
    }

    companion object {
        const val INPUT_SAMPLE_RATE_HZ = 16000
        const val FRAME_BYTES = 1280 // 40ms @ 16kHz 16-bit mono

        private val globalYueOutputActive = AtomicBoolean(false)

        fun isAnyYueOutputActive(): Boolean = globalYueOutputActive.get()

        fun computePcm16Rms(pcmBytes: ByteArray, validLength: Int = pcmBytes.size): Float {
            val safeLen = min(validLength, pcmBytes.size)
            val sampleCount = safeLen / 2
            if (sampleCount <= 0) return 0f
            var sumSq = 0.0
            var i = 0
            while (i + 1 < safeLen) {
                val lo = pcmBytes[i].toInt() and 0xFF
                val hi = pcmBytes[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val norm = sample / 32768.0
                sumSq += norm * norm
                i += 2
            }
            return min(1f, sqrt(sumSq / sampleCount).toFloat() * 1.8f)
        }
    }
}
