package com.uacompanion.riko

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveProtocolTest {

    @Test
    fun defaultSystemPrompt_enforcesYueIdentityWithoutUaOrRiko() {
        assertTrue(Prefs.DEFAULT_SYSTEM_PROMPT.contains("Your name is Yue"))
        assertTrue(Prefs.DEFAULT_SYSTEM_PROMPT.contains("Never introduce yourself as UA or Riko"))
        assertFalse(Prefs.DEFAULT_SYSTEM_PROMPT.contains("Your name is UA"))
        assertFalse(Prefs.DEFAULT_SYSTEM_PROMPT.contains("named Riko"))
    }

    @Test
    fun buildSetupJson_containsGeminiLiveAudioAndMemoryTools() {
        val raw = GeminiLiveProtocol.buildSetupJson(
            model = "gemini-2.5-flash-native-audio-preview-12-2025",
            voiceName = "Aoede",
            systemPrompt = Prefs.DEFAULT_SYSTEM_PROMPT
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
        assertTrue(setup.has("tools"))
        val decls = setup.getJSONArray("tools")
            .getJSONObject(0)
            .getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }
        assertTrue(names.contains("save_memory"))
        assertTrue(names.contains("open_app"))
        assertTrue(names.contains("web_search"))
        assertTrue(names.contains("set_alarm"))
        assertTrue(names.contains("write_note_to_folder"))
        assertTrue(names.contains("get_device_status"))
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
    fun parseServerMessage_extractsAudioTranscriptSampleRateToolCallAndFlags() {
        val msg = """
            {
              "serverContent": {
                "inputTranscription": {"text": "What is your name?"},
                "outputTranscription": {"text": "My name is Yue."},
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
        assertTrue(events.any { it is LiveServerEvent.InputTranscript && it.text == "What is your name?" })
        assertTrue(events.any { it is LiveServerEvent.OutputTranscript && it.text == "My name is Yue." })
        val audio = events.filterIsInstance<LiveServerEvent.AudioChunk>().first()
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03, 0x04), audio.pcmBytes)
        assertEquals(24000, audio.sampleRateHz)
        assertTrue(events.any { it is LiveServerEvent.TurnComplete })

        val toolMsg = """
            {
              "toolCall": {
                "functionCalls": [
                  {"id": "call_99", "name": "save_memory", "args": {"category": "identity", "fact": "User's name is Alex"}}
                ]
              }
            }
        """.trimIndent()
        val toolEvents = GeminiLiveProtocol.parseServerMessage(toolMsg)
        val tc = toolEvents.filterIsInstance<LiveServerEvent.ToolCall>().first()
        assertEquals("call_99", tc.callId)
        assertEquals("save_memory", tc.name)
        assertEquals("User's name is Alex", tc.args.getString("fact"))

        val respJson = JSONObject(GeminiLiveProtocol.buildToolResponseJson("call_99", "save_memory", "Saved"))
        assertEquals(
            "call_99",
            respJson.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0).getString("id")
        )
    }

    @Test
    fun boundedPcmQueue_preservesFifoOrderAndHandlesInterrupt() {
        val queue = BoundedPcmQueue(maxBufferBytes = 1024)
        val c1 = byteArrayOf(1, 1, 1, 1)
        val c2 = byteArrayOf(2, 2, 2, 2)
        val c3 = byteArrayOf(3, 3, 3, 3)

        assertTrue(queue.enqueue(c1, 24000))
        assertTrue(queue.enqueue(c2, 24000))
        assertTrue(queue.enqueue(c3, 24000))
        assertEquals(3, queue.depth())
        assertEquals(12, queue.bufferedBytes())

        assertArrayEquals(c1, queue.take(10)?.bytes)
        assertArrayEquals(c2, queue.take(10)?.bytes)

        val prevGen = queue.currentGeneration()
        val nextGen = queue.interrupt()
        assertTrue(nextGen > prevGen)
        assertEquals(0, queue.depth())
        assertEquals(0, queue.bufferedBytes())
    }

    @Test
    fun boundedPcmQueue_appliesBackpressureWithoutDroppingOldest() {
        val queue = BoundedPcmQueue(maxBufferBytes = 8)
        assertTrue(queue.enqueue(byteArrayOf(1, 2, 3, 4), 24000))
        assertTrue(queue.enqueue(byteArrayOf(5, 6, 7, 8), 24000))

        Thread {
            Thread.sleep(40)
            queue.take(10)
        }.start()

        assertTrue(queue.enqueue(byteArrayOf(9, 10, 11, 12), 24000, waitTimeoutMs = 500L))
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), queue.take(10)?.bytes)
        assertArrayEquals(byteArrayOf(9, 10, 11, 12), queue.take(10)?.bytes)
    }

    @Test
    fun jarvisCommandHelper_matchesAppsGreetingsUrlsAndNotes() {
        assertEquals(JarvisAgentMode.ASSISTANT, JarvisAgentMode.fromName(null))
        assertEquals(JarvisAgentMode.PHONE_CONTROL, JarvisAgentMode.fromName("phone_control"))

        val apps = listOf(
            InstalledAppInfo("YouTube", "com.google.android.youtube"),
            InstalledAppInfo("WhatsApp", "com.whatsapp"),
            InstalledAppInfo("Spotify", "com.spotify.music"),
            InstalledAppInfo("Chrome", "com.android.chrome")
        )
        assertEquals("com.google.android.youtube", JarvisCommandHelper.bestMatchingApp("yt", apps)?.packageName)
        assertEquals("com.whatsapp", JarvisCommandHelper.bestMatchingApp("WhatsApp", apps)?.packageName)
        assertEquals("com.spotify.music", JarvisCommandHelper.bestMatchingApp("spot", apps)?.packageName)

        val mems = listOf(
            MemoryEntry(id = "1", category = "identity", content = "User's name is Rohit", source = "voice")
        )
        val name = JarvisCommandHelper.extractUserDisplayName(mems, "Fallback User")
        assertEquals("Rohit", name)
        assertEquals("Good morning, Rohit", JarvisCommandHelper.greetingForHour(9, name))
        assertEquals("https://github.com/yor-senpai", JarvisCommandHelper.normalizeUrl("github.com/yor-senpai"))
        assertEquals("work_tasks.md", JarvisCommandHelper.sanitizeNoteFilename("../work tasks"))
    }

    @Test
    fun memoryBrainHelper_extractsAndRoundTripsMarkdown() {
        val extracted = MemoryBrainHelper.extractCandidatesFromUtterance(
            "My name is Rohit and I work as an Android developer. Remember that I prefer concise replies."
        )
        assertTrue(extracted.any { it.first == "identity" && it.second.contains("Rohit") })
        assertTrue(extracted.any { it.first == "work" && it.second.contains("Android developer") })
        assertTrue(extracted.any { it.second.contains("concise replies") })

        val entries = extracted.mapIndexed { idx, (cat, text) ->
            MemoryEntry(id = "mem$idx", category = cat, content = text, source = "voice")
        }
        val md = MemoryBrainHelper.toMarkdown(entries, "Rohit (test@example.com)")
        val reparsed = MemoryBrainHelper.parseMarkdown(md)
        assertEquals(entries.size, reparsed.size)
        assertTrue(reparsed.any { it.content.contains("Rohit") })
    }

    @Test
    fun parseGoogleServicesJson_extractsFirebaseAndWebClientId() {
        val sampleJson = """
            {
              "project_info": {
                "project_id": "yue-test-123",
                "storage_bucket": "yue-test-123.firebasestorage.app"
              },
              "client": [
                {
                  "client_info": {
                    "mobilesdk_app_id": "1:123456:android:abcdef",
                    "android_client_info": {"package_name": "com.uacompanion.riko"}
                  },
                  "oauth_client": [
                    {"client_id": "123456-web.apps.googleusercontent.com", "client_type": 3}
                  ],
                  "api_key": [{"current_key": "AIzaSampleKey"}]
                }
              ]
            }
        """.trimIndent()

        val parsed = FirebaseBackend.parseGoogleServicesJson(sampleJson)
        assertNotNull(parsed)
        assertEquals("yue-test-123", parsed?.projectId)
        assertEquals("1:123456:android:abcdef", parsed?.applicationId)
        assertEquals("AIzaSampleKey", parsed?.apiKey)
        assertEquals("123456-web.apps.googleusercontent.com", parsed?.webClientId)
    }

    @Test
    fun computePcm16Rms_handlesSilenceAndLoudSignal() {
        val silence = ByteArray(16)
        assertEquals(0f, AudioEngine.computePcm16Rms(silence), 0.0001f)

        val loud = byteArrayOf(0x00, 0x40, 0x00, 0x40)
        assertTrue(AudioEngine.computePcm16Rms(loud) > 0.5f)
    }

    @Test
    fun buildSetupJson_omitsEmptyParametersObjectForZeroArgToolsAndMatchesAudioFormat() {
        val raw = GeminiLiveProtocol.buildSetupJson(
            model = "models/gemini-2.5-flash-native-audio-preview-12-2025",
            voiceName = "Aoede",
            systemPrompt = Prefs.DEFAULT_SYSTEM_PROMPT
        )
        val decls = JSONObject(raw)
            .getJSONObject("setup")
            .getJSONArray("tools")
            .getJSONObject(0)
            .getJSONArray("functionDeclarations")

        val zeroArgTools = (0 until decls.length())
            .map { decls.getJSONObject(it) }
            .filter { it.getString("name") in setOf("read_screen", "list_connected_apps", "get_device_status") }

        assertEquals(3, zeroArgTools.size)
        zeroArgTools.forEach { fn ->
            assertFalse("Zero-arg tool ${fn.getString("name")} must omit empty parameters", fn.has("parameters"))
        }

        val chunk25 = JSONObject(
            GeminiLiveProtocol.buildAudioChunkJson(
                byteArrayOf(1, 2, 3, 4),
                model = "models/gemini-2.5-flash-native-audio-preview-12-2025"
            )
        ).getJSONObject("realtimeInput")
        assertTrue(chunk25.has("audio"))

        val chunk20 = JSONObject(
            GeminiLiveProtocol.buildAudioChunkJson(
                byteArrayOf(1, 2, 3, 4),
                model = "models/gemini-2.0-flash-live-001"
            )
        ).getJSONObject("realtimeInput")
        assertTrue(chunk20.has("mediaChunks"))

        val errEvents = GeminiLiveProtocol.parseServerMessage("""{"error":{"message":"Invalid argument"}}""")
        assertTrue(errEvents.any { it is LiveServerEvent.ServerError && it.message == "Invalid argument" })
    }

    @Test
    fun connectedAppsHelper_andGmailApiHelper_workCleanly() {
        val list = listOf(
            AppConnector(
                id = "c1",
                name = "Hermes",
                url = "https://example.com/hermes",
                method = "POST",
                bearerToken = "tok",
                description = "Hermes bridge"
            )
        )
        val serialized = ConnectedAppsHelper.serializeConnectors(list)
        val restored = ConnectedAppsHelper.parseConnectors(serialized)
        assertEquals(1, restored.size)
        assertEquals("Hermes", restored[0].name)

        val headers = org.json.JSONArray()
            .put(JSONObject().put("name", "From").put("value", "boss@example.com"))
            .put(JSONObject().put("name", "Subject").put("value", "Daily Brief"))
        assertEquals("boss@example.com", GmailApiHelper.extractHeader(headers, "from"))
        assertEquals("Daily Brief", GmailApiHelper.extractHeader(headers, "Subject"))
    }

    @Test
    fun musicIntentHelper_neverClaimsPlaybackWithoutVerification() {
        assertEquals(
            "Bare Minimum Finn",
            MusicIntentHelper.buildCombinedQuery("Bare Minimum", "Bare Minimum", "Finn")
        )

        val candidates = listOf(
            MusicCandidate("Bare Minimum", "Finn"),
            MusicCandidate("Bare Minimum (Acoustic)", "Someone Else")
        )
        val (selected, ambiguous) = MusicIntentHelper.selectBestOrAmbiguous("Bare Minimum", candidates)
        assertEquals("Bare Minimum", selected?.title)
        assertTrue(ambiguous.isEmpty())

        val unverifiedStatus = MusicPlaybackStatus(
            verifiedPlaying = false,
            appPackage = "com.spotify.music",
            trackTitle = "",
            trackArtist = "",
            stateLabel = "STATE_PAUSED"
        )
        val unverifiedResult = MusicIntentHelper.formatVerificationMessage(
            resolvedTitle = "Bare Minimum",
            resolvedArtist = "Finn",
            targetAppLabel = "Spotify",
            status = unverifiedStatus
        )
        assertFalse(unverifiedResult.success)
        assertTrue(unverifiedResult.toolResponse.startsWith("FOUND_NOT_CONFIRMED"))

        val verifiedStatus = unverifiedStatus.copy(
            verifiedPlaying = true,
            trackTitle = "Bare Minimum",
            trackArtist = "Finn",
            stateLabel = "STATE_PLAYING"
        )
        val verifiedResult = MusicIntentHelper.formatVerificationMessage(
            resolvedTitle = "Bare Minimum",
            resolvedArtist = "Finn",
            targetAppLabel = "Spotify",
            status = verifiedStatus
        )
        assertTrue(verifiedResult.success)
        assertTrue(verifiedResult.toolResponse.startsWith("VERIFIED_PLAYING"))
    }

    @Test
    fun vrmValidator_andProfileDataHelper_andSecretMasking_workCleanly() {
        val badHeader = "NOTVRM1234567890123456".toByteArray()
        assertFalse(VrmValidator.validateVrmHeader(badHeader).first)

        val glbNoVrm = "glTF\u0002\u0000\u0000\u0000\u0020\u0000\u0000\u0000JSON{\"asset\":{}}".toByteArray()
        assertFalse(VrmValidator.validateVrmHeader(glbNoVrm).first)

        val validVrm = "glTF\u0002\u0000\u0000\u0000\u0020\u0000\u0000\u0000JSON{\"extensionsUsed\":[\"VRM\"]}".toByteArray()
        assertTrue(VrmValidator.validateVrmHeader(validVrm).first)

        val remindersJson = ProfileDataHelper.serializeReminders(
            listOf(ReminderItem("r1", "Check emails", completed = false, createdAtMs = 100L))
        )
        val reminders = ProfileDataHelper.parseReminders(remindersJson)
        assertEquals(1, reminders.size)
        assertEquals("Check emails", reminders[0].text)

        val routinesJson = ProfileDataHelper.serializeRoutines(
            listOf(RoutineItem("rt1", "Good morning", "weather -> memory_dates -> web_search"))
        )
        val routines = ProfileDataHelper.parseRoutines(routinesJson)
        assertEquals(1, routines.size)
        assertEquals("Good morning", routines[0].title)

        assertEquals("AIza…wXYZ", Prefs.maskSecret("AIza1234567890wXYZ"))
        assertEquals("Not set", Prefs.maskSecret(""))
    }

    @Test
    fun v1MinimalSetup_omitsToolsCleanly() {
        val raw = GeminiLiveProtocol.buildSetupJson(
            model = "models/gemini-2.5-flash-native-audio-preview-12-2025",
            voiceName = "Kore",
            systemPrompt = Prefs.DEFAULT_SYSTEM_PROMPT,
            enableMemoryTools = false
        )
        val setup = JSONObject(raw).getJSONObject("setup")
        assertFalse(setup.has("tools"))
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", setup.getString("model"))
    }
}
