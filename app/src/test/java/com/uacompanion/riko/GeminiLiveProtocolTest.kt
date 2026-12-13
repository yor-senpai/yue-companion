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
    fun defaultSystemPrompt_enforcesYueIdentityWithoutLegacyNamesOrSenpai() {
        assertTrue(Prefs.DEFAULT_SYSTEM_PROMPT.contains("sole identity is Yue"))
        assertTrue(Prefs.DEFAULT_SYSTEM_PROMPT.contains("NEVER call the user 'senpai'"))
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
    fun memoryBrainHelper_extractsRelationshipsAndRoundTripsMarkdown() {
        val extracted = MemoryBrainHelper.extractCandidatesFromUtterance(
            "My name is Rohit and I work as an Android developer. Meri bandi Priya mujhse gussa hai. Remember that I prefer concise replies."
        )
        assertTrue(extracted.any { it.first == "identity" && it.second.contains("Rohit") })
        assertTrue(extracted.any { it.first == "work" && it.second.contains("Android developer") })
        assertTrue(extracted.any { it.first == "relationship" && it.second.contains("Priya") })
        assertTrue(extracted.any { it.second.contains("concise replies") })

        val entries = extracted.mapIndexed { idx, (cat, text) ->
            MemoryEntry(id = "mem$idx", category = cat, content = text, source = "voice")
        }
        val md = MemoryBrainHelper.toMarkdown(entries, "Rohit (test@example.com)")
        val reparsed = MemoryBrainHelper.parseMarkdown(md)
        assertEquals(entries.size, reparsed.size)
        assertTrue(reparsed.any { it.content.contains("Rohit") })
        assertTrue(reparsed.any { it.category == "relationship" && it.content.contains("Priya") })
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

    @Test
    fun voiceStateMachine_enforces11StatesAndValidTransitions() {
        assertEquals(11, VoiceSessionState.entries.size)
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.IDLE, VoiceSessionState.WAKE_WORD_DETECTED))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.WAKE_WORD_DETECTED, VoiceSessionState.CONNECTING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.IDLE, VoiceSessionState.CONNECTING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.CONNECTING, VoiceSessionState.CONNECTED))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.CONNECTED, VoiceSessionState.LISTENING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.LISTENING, VoiceSessionState.USER_SPEAKING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.USER_SPEAKING, VoiceSessionState.PROCESSING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.PROCESSING, VoiceSessionState.YUE_SPEAKING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.YUE_SPEAKING, VoiceSessionState.LISTENING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.LISTENING, VoiceSessionState.RECONNECTING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.RECONNECTING, VoiceSessionState.ERROR))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.LISTENING, VoiceSessionState.STOPPING))
        assertTrue(VoiceStateMachine.canTransition(VoiceSessionState.STOPPING, VoiceSessionState.IDLE))

        // Invalid jumps must be rejected so mic/playback loops cannot thrash state
        assertFalse(VoiceStateMachine.canTransition(VoiceSessionState.IDLE, VoiceSessionState.LISTENING))
        assertFalse(VoiceStateMachine.canTransition(VoiceSessionState.IDLE, VoiceSessionState.YUE_SPEAKING))
        assertFalse(VoiceStateMachine.canTransition(VoiceSessionState.STOPPING, VoiceSessionState.LISTENING))
        assertFalse(VoiceStateMachine.canTransition(VoiceSessionState.STOPPING, VoiceSessionState.CONNECTED))

        assertTrue(VoiceStateMachine.isActiveSession(VoiceSessionState.LISTENING))
        assertTrue(VoiceStateMachine.isActiveSession(VoiceSessionState.YUE_SPEAKING))
        assertFalse(VoiceStateMachine.isActiveSession(VoiceSessionState.IDLE))
        assertFalse(VoiceStateMachine.isActiveSession(VoiceSessionState.ERROR))
        assertFalse(VoiceStateMachine.isActiveSession(VoiceSessionState.STOPPING))
    }

    @Test
    fun voiceActivityDetector_handlesPreRollHangoverEchoGuardAndBargeIn() {
        val vad = VoiceActivityDetector(
            preRollCapacity = 4,
            onsetFramesRequired = 2,
            silenceHangoverFrames = 3,
            bargeInFramesRequired = 2
        )
        val quiet = ByteArray(64)
        val voice = ByteArray(64) { 0x3F }

        // Pre-speech ambient frames stay quiet and warm pre-roll buffer
        val q1 = vad.processFrame(quiet, rms = 0.01f, isYueSpeaking = false, nowMs = 100L)
        assertEquals(VadEvent.NONE, q1.event)
        assertFalse(vad.isUserSpeaking)

        // Two consecutive speech frames trigger SPEECH_STARTED with buffered pre-roll
        val s1 = vad.processFrame(voice, rms = 0.12f, isYueSpeaking = false, nowMs = 140L)
        assertEquals(VadEvent.NONE, s1.event)
        val s2 = vad.processFrame(voice, rms = 0.14f, isYueSpeaking = false, nowMs = 180L)
        assertEquals(VadEvent.SPEECH_STARTED, s2.event)
        assertTrue(s2.framesToSend.size >= 2)
        assertTrue(vad.isUserSpeaking)

        // Sustained silence ends user utterance cleanly after hangover frames
        vad.processFrame(quiet, rms = 0.005f, isYueSpeaking = false, nowMs = 220L)
        vad.processFrame(quiet, rms = 0.005f, isYueSpeaking = false, nowMs = 260L)
        val end = vad.processFrame(quiet, rms = 0.005f, isYueSpeaking = false, nowMs = 300L)
        assertEquals(VadEvent.SPEECH_ENDED, end.event)
        assertFalse(vad.isUserSpeaking)

        // Normal room level during Yue playback is echo-gated, whereas loud speech triggers BARGE_IN
        val bleed = vad.processFrame(voice, rms = 0.09f, isYueSpeaking = true, nowMs = 500L)
        assertEquals(VadEvent.NONE, bleed.event)
        val b1 = vad.processFrame(voice, rms = 0.35f, isYueSpeaking = true, nowMs = 540L)
        assertEquals(VadEvent.NONE, b1.event)
        val b2 = vad.processFrame(voice, rms = 0.38f, isYueSpeaking = true, nowMs = 580L)
        assertEquals(VadEvent.BARGE_IN, b2.event)
    }

    @Test
    fun pcmLipSyncAnalyzer_extractsVisemesAndZerosOnSilence() {
        val sampleCount = 480
        val voiced = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = (kotlin.math.sin(i * 0.18) * 16000.0).toInt().toShort()
            voiced[i * 2] = (s.toInt() and 0xFF).toByte()
            voiced[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }

        val active = PcmLipSyncAnalyzer.analyze(voiced, voiced.size, isSpeaking = true)
        assertTrue(active.isSpeaking)
        assertTrue(active.rms > 0.1f)
        assertTrue(active.aa > 0.1f)
        assertTrue(active.jaw > 0.05f)

        val muted = PcmLipSyncAnalyzer.analyze(voiced, voiced.size, isSpeaking = false)
        assertFalse(muted.isSpeaking)
        assertEquals(0f, muted.jaw, 0.0001f)

        val quiet = ByteArray(sampleCount * 2)
        val silent = PcmLipSyncAnalyzer.analyze(quiet, quiet.size, isSpeaking = true)
        assertFalse(silent.isSpeaking)
        assertEquals(0f, silent.aa, 0.0001f)
    }

    @Test
    fun emotionContextAnalyzer_andPresetsMapCleanly() {
        assertEquals(YueEmotion.HAPPY, EmotionContextAnalyzer.inferFromTranscript("Haha, that is wonderful!"))
        assertEquals(YueEmotion.SAD, EmotionContextAnalyzer.inferFromTranscript("Sorry, that failed to connect."))
        assertEquals(YueEmotion.THINKING, EmotionContextAnalyzer.inferFromTranscript("Let me check your calendar."))
        assertEquals(YueEmotion.SURPRISED, EmotionContextAnalyzer.inferFromTranscript("Whoa, no way!"))
        assertEquals(YueEmotion.CONFIDENT, EmotionContextAnalyzer.inferFromTranscript("Done, alarm is set for 7 AM."))
        assertEquals(YueEmotion.CURIOUS, EmotionContextAnalyzer.inferFromTranscript("Which playlist did you mean?"))

        assertEquals(VrmQuality.AUTOMATIC, VrmQuality.fromName("AUTO"))
        assertEquals(VrmQuality.AUTOMATIC, VrmQuality.fromName("AUTOMATIC"))
        assertEquals(VrmQuality.MEDIUM, VrmQuality.fromName("BALANCED"))
        assertEquals(VrmQuality.MEDIUM, VrmQuality.fromName("MEDIUM"))
        assertEquals(VrmQuality.LOW, VrmQuality.fromName("low"))
        assertEquals(VrmQuality.HIGH, VrmQuality.fromName("HIGH"))

        assertEquals(YueThemePreset.MIDNIGHT, YueThemePreset.fromKey("EMERALD"))
        assertEquals(YueThemePreset.OBSIDIAN, YueThemePreset.fromKey("OBSIDIAN"))
        assertEquals(YueThemePreset.DUSK, YueThemePreset.fromKey("dusk"))
    }

    @Test
    fun v1VoiceRestoration_andFeminineHinglishRules_areEnforced() {
        assertEquals("Aoede", Prefs.DEFAULT_VOICE)
        assertEquals("Aoede", Prefs.SUPPORTED_VOICES.first())
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", Prefs.DEFAULT_MODEL)

        val prompt = Prefs.DEFAULT_SYSTEM_PROMPT
        assertTrue(prompt.contains("sole identity is Yue"))
        assertTrue(prompt.contains("NEVER call the user 'senpai'"))
        assertTrue(prompt.contains("Main kar sakti hoon"))
        assertTrue(prompt.contains("Roman-script Hinglish"))
        assertTrue(prompt.contains("NEVER Devanagari"))
    }

    @Test
    fun toolRegistry_validatesRequiredArgumentsAndCanonicalAliases() {
        assertEquals("tap_element", ToolRegistry.canonicalName("tap_screen_element"))
        assertEquals("type_text", ToolRegistry.canonicalName("type_text_on_screen"))
        assertEquals("press_back", ToolRegistry.canonicalName("press_system_button"))
        assertEquals("capture_screen_context", ToolRegistry.canonicalName("analyze_screen_vision"))

        val badOpen = ToolRegistry.validateArgs("open_app", JSONObject())
        assertFalse(badOpen.first)
        val okOpen = ToolRegistry.validateArgs("open_app", JSONObject().put("app_name", "YouTube"))
        assertTrue(okOpen.first)

        val names = ToolRegistry.DEFINITIONS.map { it.name }.toSet()
        assertTrue(names.containsAll(listOf("open_app", "search_screen", "tap_element", "type_text", "scroll_screen", "press_back", "read_screen", "capture_screen_context", "media_play", "media_pause", "media_next", "media_previous", "check_app_status", "play_next_result", "retry_last_command", "search_files", "list_files", "rename_file", "move_file", "delete_file")))
        assertTrue(ToolRegistry.DEFINITIONS.first { it.name == "delete_file" }.sensitive)
    }

    @Test
    fun wakeWordMatcher_andResponseSanitizer_enforceFeminineGrammar() {
        assertTrue(WakeWordMatcher.matchesWakePhrase("hey yue", isFinalResult = false))
        assertTrue(WakeWordMatcher.matchesWakePhrase("hey you", isFinalResult = false))
        assertTrue(WakeWordMatcher.matchesWakePhrase("ok yue", isFinalResult = true))
        assertTrue(WakeWordMatcher.matchesWakePhrase("yue", isFinalResult = true))
        assertFalse(WakeWordMatcher.matchesWakePhrase("thank you very much for helping me", isFinalResult = true))
        assertFalse(WakeWordMatcher.matchesWakePhrase("[unk]", isFinalResult = true))

        val rawLeak = "Haan senpai! `list_installed_apps` tool query: youtube\n`open_app` tool query: com.google.android.youtube\nMain open kar raha hoon aur main dekh lunga."
        val cleaned = YueResponseSanitizer.sanitizeOutputText(rawLeak, "Rohit")
        assertFalse(cleaned.contains("senpai", ignoreCase = true))
        assertFalse(cleaned.contains("tool query", ignoreCase = true))
        assertTrue(cleaned.contains("Rohit"))
        assertTrue(cleaned.contains("kar rahi hoon"))
        assertTrue(cleaned.contains("dekh lungi"))
    }

    @Test
    fun geminiModelCatalog_separatesTextAndLiveModelsAndClassifiesHttpErrors() {
        val rawModels = """
            {
              "models": [
                {
                  "name": "models/gemini-3.5-flash-lite",
                  "displayName": "Gemini 3.5 Flash-Lite",
                  "supportedGenerationMethods": ["generateContent", "streamGenerateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash-native-audio-preview-12-2025",
                  "displayName": "Gemini 2.5 Flash Native Audio Preview",
                  "supportedGenerationMethods": ["bidiGenerateContent"]
                }
              ]
            }
        """.trimIndent()
        val parsed = GeminiModelCatalog.parseModelsListJson(rawModels)
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].supportsGenerateContent)
        assertFalse(parsed[0].supportsBidiLive)
        assertTrue(parsed[1].supportsBidiLive)
        assertTrue(parsed[1].supportsNativeAudio)

        assertTrue(GeminiModelCatalog.isTextOnlyModelName("models/gemini-3.5-flash-lite"))
        assertTrue(GeminiModelCatalog.isTextOnlyModelName("models/gemini-2.5-flash"))
        assertTrue(GeminiModelCatalog.isKnownLiveAudioCapable("models/gemini-2.5-flash-native-audio-preview-12-2025"))
        assertFalse(GeminiModelCatalog.isKnownLiveAudioCapable("models/gemini-3.5-flash-lite"))

        val e404 = GeminiModelCatalog.classifyError(404, "models/gemini-2.5-flash is no longer available to new users")
        assertEquals(GeminiErrorCategory.MODEL_NOT_FOUND, e404.category)
        assertTrue(e404.shouldFallbackModel)

        val e1007 = GeminiModelCatalog.classifyError(1007, "The audio content type (CONTENT_TYPE_AUDIO) is not supported for this model")
        assertEquals(GeminiErrorCategory.AUDIO_MODALITY_MISMATCH, e1007.category)
        assertTrue(e1007.shouldFallbackModel)

        val e429 = GeminiModelCatalog.classifyError(429, "Quota exceeded")
        assertEquals(GeminiErrorCategory.RATE_LIMITED, e429.category)
        assertTrue(e429.shouldRetry)

        val e400 = GeminiModelCatalog.classifyError(400, "Invalid field")
        assertEquals(GeminiErrorCategory.BAD_REQUEST, e400.category)
        assertFalse(e400.shouldRetry)

        val e503 = GeminiModelCatalog.classifyError(503, "Service unavailable")
        assertEquals(GeminiErrorCategory.SERVICE_UNAVAILABLE, e503.category)
        assertTrue(e503.shouldRetry)
    }

    @Test
    fun memoryRelevanceScorer_isolatesUnrelatedTopicsAndHonorsExpiration() {
        val now = 1_700_000_000_000L
        val smartwatch = MemoryEntry(
            id = "m-sw",
            category = "fact",
            content = "User's smartwatch battery was 25% yesterday",
            source = "voice",
            createdAtMs = now - 3600_000L,
            updatedAtMs = now - 3600_000L
        )
        val expiredTopic = MemoryEntry(
            id = "m-exp",
            category = "fact",
            content = "Temporary smartwatch alert",
            source = "voice",
            createdAtMs = now - 7200_000L,
            updatedAtMs = now - 7200_000L,
            expiresAtMs = now - 1000L
        )

        val weatherTokens = MemoryBrainHelper.tokenizeForRelevance("Aaj weather kaisa hai?")
        assertTrue(MemoryBrainHelper.scoreRelevance(smartwatch, weatherTokens, now) < 20)

        val watchTokens = MemoryBrainHelper.tokenizeForRelevance("Meri smartwatch ki battery check karo")
        assertTrue(MemoryBrainHelper.scoreRelevance(smartwatch, watchTokens, now) >= 35)
        assertEquals(-1, MemoryBrainHelper.scoreRelevance(expiredTopic, watchTokens, now))
    }

    @Test
    fun pipelineMetricsTracker_recordsLatencyAndSuppressesDuplicateErrors() {
        PipelineMetricsTracker.resetErrorDeduplicator()
        PipelineMetricsTracker.recordStageLatency("text_api", 420L)
        assertEquals(420L, PipelineMetricsTracker.getStageLatency("text_api"))
        assertTrue(PipelineMetricsTracker.shouldEmitError("Network error 503", windowMs = 5000L))
        assertFalse(PipelineMetricsTracker.shouldEmitError("Network error 503", windowMs = 5000L))
        assertTrue(PipelineMetricsTracker.shouldEmitError("Different error 400", windowMs = 5000L))
    }

    @Test
    fun commandRecord_roundTripsJsonWithAllStatuses() {
        assertEquals(8, CommandStatus.entries.size)
        val rec = CommandRecord(
            intent = "open YouTube and play Criminal",
            actionName = "play_music",
            targetApp = "YouTube",
            targetPackage = "com.google.android.youtube",
            query = "Criminal",
            currentStep = "Verify playback",
            status = CommandStatus.VERIFYING,
            result = "VERIFIED_PLAYING",
            verificationStatus = "STATE_PLAYING"
        )
        val parsed = CommandRecord.fromJson(rec.toJson())
        assertNotNull(parsed)
        assertEquals(CommandStatus.VERIFYING, parsed?.status)
        assertEquals("com.google.android.youtube", parsed?.targetPackage)
        assertEquals("Criminal", parsed?.query)
    }

    @Test
    fun musicPlaybackEvaluator_preventsYueVoiceFalsePositives() {
        // Yue's own voice active on AudioManager must NEVER falsely verify external music
        assertFalse(
            MusicIntentHelper.evaluateExternalPlayback(
                controllerPackage = null,
                ownPackage = "com.uacompanion.riko",
                playbackState = null,
                isAudioManagerMusicActive = true,
                isYueVoiceOutputActive = true,
                hasAccPauseUi = true
            )
        )
        // Own package MediaController must be ignored
        assertFalse(
            MusicIntentHelper.evaluateExternalPlayback(
                controllerPackage = "com.uacompanion.riko",
                ownPackage = "com.uacompanion.riko",
                playbackState = android.media.session.PlaybackState.STATE_PLAYING,
                isAudioManagerMusicActive = true,
                isYueVoiceOutputActive = false,
                hasAccPauseUi = false
            )
        )
        // External Spotify controller STATE_PAUSED must NOT verify playing even if AudioManager active
        assertFalse(
            MusicIntentHelper.evaluateExternalPlayback(
                controllerPackage = "com.spotify.music",
                ownPackage = "com.uacompanion.riko",
                playbackState = android.media.session.PlaybackState.STATE_PAUSED,
                isAudioManagerMusicActive = true,
                isYueVoiceOutputActive = true,
                hasAccPauseUi = false
            )
        )
        // External Spotify controller STATE_PLAYING verifies cleanly
        assertTrue(
            MusicIntentHelper.evaluateExternalPlayback(
                controllerPackage = "com.spotify.music",
                ownPackage = "com.uacompanion.riko",
                playbackState = android.media.session.PlaybackState.STATE_PLAYING,
                isAudioManagerMusicActive = true,
                isYueVoiceOutputActive = false,
                hasAccPauseUi = false
            )
        )
    }
}
