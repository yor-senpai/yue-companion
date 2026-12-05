package com.uacompanion.riko

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.sqrt

data class PcmAudioPacket(
    val bytes: ByteArray,
    val sampleRateHz: Int,
    val generation: Long
)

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
    val activeMicSource: String = "None",
    val isRecording: Boolean = false,
    val isPlaying: Boolean = false
)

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
                    // Interrupted while waiting for backpressure: abort old-turn chunk cleanly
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
        // 4 MB ~= 83 seconds of 24kHz 16-bit mono PCM: plenty for long responses, safe on 2GB RAM
        const val DEFAULT_MAX_BUFFER_BYTES = 4 * 1024 * 1024
    }
}

class AudioEngine(
    private val onMicChunk: (ByteArray, Int) -> Unit,
    private val onMouthLevel: (Float) -> Unit,
    private val onSpeakingChanged: (Boolean) -> Unit,
    private val onMicLevel: (Float) -> Unit = {},
    private val onMicError: (String) -> Unit = {}
) {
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

    private val isRecordingFlag = AtomicBoolean(false)
    private val isPlayerRunningFlag = AtomicBoolean(false)
    private val lastSpeakingFlag = AtomicBoolean(false)

    private val chunksReceived = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val queueOverflows = AtomicLong(0L)
    private val bytesWritten = AtomicLong(0L)
    private val partialWrites = AtomicLong(0L)
    private val playbackInterruptions = AtomicLong(0L)
    private val turnCompletions = AtomicLong(0L)
    private val audioTrackErrors = AtomicLong(0L)
    private val micChunksSent = AtomicLong(0L)
    private val activeOutputSampleRate = AtomicInteger(24000)
    @Volatile
    private var activeMicSourceName: String = "None"

    fun startPlayback(sampleRateHz: Int = 24000) {
        if (isPlayerRunningFlag.get()) return
        playbackQueue.reopen()
        isPlayerRunningFlag.set(true)
        ensureAudioTrack(sampleRateHz)

        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var lastMouthUpdateMs = 0L
            var idleSinceMs = 0L

            while (isPlayerRunningFlag.get()) {
                val packet = playbackQueue.take(120L)
                if (packet == null) {
                    if (lastSpeakingFlag.get()) {
                        val now = System.currentTimeMillis()
                        if (idleSinceMs == 0L) {
                            idleSinceMs = now
                        } else if (now - idleSinceMs >= 320L) {
                            // Only close mouth after sustained silence gap so jitter doesn't clip speech
                            lastSpeakingFlag.set(false)
                            onMouthLevel(0f)
                            onSpeakingChanged(false)
                            idleSinceMs = 0L
                        }
                    }
                    continue
                }

                idleSinceMs = 0L
                if (packet.generation != playbackQueue.currentGeneration()) {
                    continue
                }

                if (!lastSpeakingFlag.getAndSet(true)) {
                    onSpeakingChanged(true)
                }

                writePacketFully(packet)

                val now = System.currentTimeMillis()
                if (now - lastMouthUpdateMs >= 33L) {
                    lastMouthUpdateMs = now
                    onMouthLevel(computePcm16Rms(packet.bytes))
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

            val bufferSize = maxOf(minBuf * 2, sampleRateHz * 2 / 2) // ~500ms smooth hardware ring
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

            track.play()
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
    }

    fun interruptPlayback() {
        playbackInterruptions.incrementAndGet()
        playbackQueue.interrupt()
        synchronized(trackLock) {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.play()
            } catch (_: Exception) {
                audioTrackErrors.incrementAndGet()
            }
        }
        if (lastSpeakingFlag.getAndSet(false)) {
            onMouthLevel(0f)
            onSpeakingChanged(false)
        }
    }

    fun stopPlayback() {
        isPlayerRunningFlag.set(false)
        playbackQueue.closeAndClear()
        playThread?.interrupt()
        playThread = null
        synchronized(trackLock) {
            releaseTrackInternal()
        }
        if (lastSpeakingFlag.getAndSet(false)) {
            onMouthLevel(0f)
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

        val sampleRate = INPUT_SAMPLE_RATE_HZ
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false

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

        val record = chosenRecord ?: return false
        activeMicSourceName = chosenLabel

        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
            // Optional hardware effects
        }

        audioRecord = record
        isRecordingFlag.set(true)

        recordThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val frame = ByteArray(3200) // 100ms @ 16kHz 16-bit mono
            var consecutiveErrors = 0
            while (isRecordingFlag.get()) {
                val read = record.read(frame, 0, frame.size)
                if (!isRecordingFlag.get()) break
                if (read > 0) {
                    consecutiveErrors = 0
                    micChunksSent.incrementAndGet()
                    onMicChunk(frame, read)
                    if (!lastSpeakingFlag.get()) {
                        onMicLevel(computePcm16Rms(frame, read))
                    }
                } else if (read < 0) {
                    consecutiveErrors++
                    if (consecutiveErrors >= 6 && isRecordingFlag.get()) {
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

    fun stopRecording() = synchronized(recordLock) {
        if (!isRecordingFlag.getAndSet(false)) return
        recordThread?.interrupt()
        recordThread = null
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
            activeMicSource = activeMicSourceName,
            isRecording = isRecordingFlag.get(),
            isPlaying = lastSpeakingFlag.get()
        )
    }

    fun release() {
        stopRecording()
        stopPlayback()
    }

    companion object {
        const val INPUT_SAMPLE_RATE_HZ = 16000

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
