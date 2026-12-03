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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.sqrt

class AudioEngine(
    private val onMicChunk: (ByteArray, Int) -> Unit,
    private val onMouthLevel: (Float) -> Unit,
    private val onSpeakingChanged: (Boolean) -> Unit
) {
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var recordThread: Thread? = null

    private var audioTrack: AudioTrack? = null
    private var playThread: Thread? = null
    private val playbackQueue = ArrayBlockingQueue<ByteArray>(160)

    @Volatile
    private var isRecording = false

    @Volatile
    private var isPlayerRunning = false

    @Volatile
    private var lastSpeaking = false

    fun startPlayback() {
        if (isPlayerRunning) return
        isPlayerRunning = true

        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuf, sampleRate * 2 / 4)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()

        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var lastMouthUpdateMs = 0L
            while (isPlayerRunning) {
                try {
                    val chunk = playbackQueue.poll(120, TimeUnit.MILLISECONDS)
                    if (chunk == null) {
                        if (lastSpeaking) {
                            lastSpeaking = false
                            onMouthLevel(0f)
                            onSpeakingChanged(false)
                        }
                        continue
                    }

                    if (!lastSpeaking) {
                        lastSpeaking = true
                        onSpeakingChanged(true)
                    }

                    audioTrack?.write(chunk, 0, chunk.size)

                    val now = System.currentTimeMillis()
                    if (now - lastMouthUpdateMs >= 33L) {
                        lastMouthUpdateMs = now
                        val rms = computePcm16Rms(chunk)
                        onMouthLevel(rms)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    // Keep playback loop alive on transient errors
                }
            }
        }, "riko-audio-play").apply { start() }
    }

    fun enqueuePcm24k(pcmBytes: ByteArray) {
        if (!isPlayerRunning) startPlayback()
        if (!playbackQueue.offer(pcmBytes)) {
            playbackQueue.poll()
            playbackQueue.offer(pcmBytes)
        }
    }

    fun interruptPlayback() {
        playbackQueue.clear()
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        } catch (_: Exception) {
        }
        if (lastSpeaking) {
            lastSpeaking = false
            onMouthLevel(0f)
            onSpeakingChanged(false)
        }
    }

    fun stopPlayback() {
        isPlayerRunning = false
        playbackQueue.clear()
        playThread?.interrupt()
        playThread = null
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
        if (lastSpeaking) {
            lastSpeaking = false
            onMouthLevel(0f)
            onSpeakingChanged(false)
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(): Boolean {
        if (isRecording) return true

        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false

        val bufferSize = maxOf(minBuf * 2, 6400)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (_: Exception) {
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
            // Hardware audio effects are optional
        }

        audioRecord = record
        isRecording = true
        record.startRecording()

        recordThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val frame = ByteArray(3200) // 100ms @ 16kHz 16-bit mono
            while (isRecording) {
                val read = record.read(frame, 0, frame.size)
                if (read > 0) {
                    onMicChunk(frame, read)
                }
            }
        }, "riko-audio-rec").apply { start() }

        return true
    }

    fun stopRecording() {
        if (!isRecording) return
        isRecording = false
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

    fun release() {
        stopRecording()
        stopPlayback()
    }

    companion object {
        fun computePcm16Rms(pcmBytes: ByteArray): Float {
            val sampleCount = pcmBytes.size / 2
            if (sampleCount <= 0) return 0f
            var sumSq = 0.0
            var i = 0
            while (i + 1 < pcmBytes.size) {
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
