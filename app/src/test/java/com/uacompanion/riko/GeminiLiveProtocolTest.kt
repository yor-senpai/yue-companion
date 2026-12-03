package com.uacompanion.riko

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveProtocolTest {

    @Test
    fun buildSetupJson_containsGeminiLiveAudioConfig() {
        val raw = GeminiLiveProtocol.buildSetupJson(
            model = "gemini-2.5-flash-native-audio-preview-12-2025",
            voiceName = "Aoede",
            systemPrompt = "You are Riko."
        )
        val root = JSONObject(raw)
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", setup.getString("model"))

        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg.getJSONArray("responseModalities").getString(0))
        val voice = genCfg
            .getJSONObject("speechConfig")
            .getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig")
            .getString("voiceName")
        assertEquals("Aoede", voice)
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
    }

    @Test
    fun buildAudioChunkJson_encodes16kPcmBase64() {
        val sample = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val raw = GeminiLiveProtocol.buildAudioChunkJson(sample)
        val audio = JSONObject(raw).getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertEquals("AQIDBA==", audio.getString("data"))
    }

    @Test
    fun parseServerMessage_extractsAudioTranscriptAndFlags() {
        val msg = """
            {
              "serverContent": {
                "inputTranscription": {"text": "Hey Riko"},
                "outputTranscription": {"text": "What is it, senpai?"},
                "modelTurn": {
                  "parts": [
                    {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "AQIDBA=="}}
                  ]
                },
                "interrupted": false,
                "turnComplete": true
              }
            }
        """.trimIndent()

        val events = GeminiLiveProtocol.parseServerMessage(msg)
        assertTrue(events.any { it is LiveServerEvent.InputTranscript && it.text == "Hey Riko" })
        assertTrue(events.any { it is LiveServerEvent.OutputTranscript && it.text == "What is it, senpai?" })
        val audio = events.filterIsInstance<LiveServerEvent.AudioChunk>().first()
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03, 0x04), audio.pcmBytes)
        assertTrue(events.any { it is LiveServerEvent.TurnComplete })
    }

    @Test
    fun computePcm16Rms_handlesSilenceAndLoudSignal() {
        val silence = ByteArray(16)
        assertEquals(0f, AudioEngine.computePcm16Rms(silence), 0.0001f)

        val loud = byteArrayOf(0x00, 0x40, 0x00, 0x40) // 16384 in little-endian
        assertTrue(AudioEngine.computePcm16Rms(loud) > 0.5f)
    }
}
