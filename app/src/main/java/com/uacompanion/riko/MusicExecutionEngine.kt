package com.uacompanion.riko

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class MusicCandidate(
    val title: String,
    val artist: String,
    val album: String = ""
)

data class MusicPlaybackStatus(
    val verifiedPlaying: Boolean,
    val appPackage: String,
    val trackTitle: String,
    val trackArtist: String,
    val stateLabel: String
)

object MusicIntentHelper {

    val KNOWN_MUSIC_PACKAGES = listOf(
        "com.spotify.music" to "Spotify",
        "com.google.android.apps.youtube.music" to "YouTube Music",
        "com.apple.android.music" to "Apple Music",
        "com.amazon.mp3" to "Amazon Music",
        "com.jio.media.jiobeats" to "JioSaavn",
        "com.bsbportal.music" to "Wynk Music",
        "com.gaana" to "Gaana",
        "com.google.android.youtube" to "YouTube"
    )

    fun buildCombinedQuery(query: String, title: String, artist: String): String {
        val t = title.trim()
        val a = artist.trim()
        val q = query.trim()
        return when {
            t.isNotBlank() && a.isNotBlank() -> "$t $a"
            q.isNotBlank() -> q
            t.isNotBlank() -> t
            else -> ""
        }
    }

    fun selectBestOrAmbiguous(
        query: String,
        candidates: List<MusicCandidate>
    ): Pair<MusicCandidate?, List<MusicCandidate>> {
        if (candidates.isEmpty()) return null to emptyList()
        val normQ = query.trim().lowercase(Locale.US)
        val exact = candidates.firstOrNull {
            it.title.equals(normQ, ignoreCase = true) ||
                "${it.title} ${it.artist}".equals(normQ, ignoreCase = true) ||
                "${it.title} by ${it.artist}".equals(normQ, ignoreCase = true)
        }
        if (exact != null) return exact to emptyList()

        // If user supplied a very short ambiguous single word and multiple distinct tracks exist
        val distinctTitles = candidates.map { "${it.title} — ${it.artist}" }.distinct()
        val hasPartialContain = candidates.count {
            normQ.contains(it.title.lowercase(Locale.US)) ||
                it.title.lowercase(Locale.US).contains(normQ)
        }
        if (normQ.length <= 4 && distinctTitles.size >= 3 && hasPartialContain >= 2) {
            return null to candidates.take(3)
        }
        return candidates.first() to emptyList()
    }

    fun evaluateExternalPlayback(
        controllerPackage: String?,
        ownPackage: String,
        playbackState: Int?,
        isAudioManagerMusicActive: Boolean,
        isYueVoiceOutputActive: Boolean,
        hasAccPauseUi: Boolean
    ): Boolean {
        if (controllerPackage != null && !controllerPackage.equals(ownPackage, ignoreCase = true)) {
            // PlaybackState.STATE_PLAYING == 3, PlaybackState.STATE_BUFFERING == 6
            return playbackState == PlaybackState.STATE_PLAYING ||
                playbackState == PlaybackState.STATE_BUFFERING
        }
        // Without an external MediaController, never let Yue's own speech trigger a false positive
        if (isYueVoiceOutputActive) return false
        return isAudioManagerMusicActive && hasAccPauseUi
    }

    fun formatVerificationMessage(
        resolvedTitle: String,
        resolvedArtist: String,
        targetAppLabel: String,
        status: MusicPlaybackStatus,
        automationNote: String = ""
    ): AgentActionResult {
        val label = if (resolvedArtist.isNotBlank()) "$resolvedTitle — $resolvedArtist" else resolvedTitle
        val extra = if (automationNote.isNotBlank()) " [$automationNote]" else ""
        return if (status.verifiedPlaying) {
            val activeInfo = buildString {
                if (status.trackTitle.isNotBlank()) append(status.trackTitle) else append(label)
                if (status.trackArtist.isNotBlank()) append(" — ${status.trackArtist}")
            }
            AgentActionResult(
                success = true,
                orbNodeKey = "APPS",
                badgeText = "Playing: $activeInfo",
                toolResponse = "VERIFIED_PLAYING: Opened $targetAppLabel and confirmed active playback ($activeInfo, state=${status.stateLabel}).$extra"
            )
        } else {
            AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "Not Playing: $label",
                toolResponse = "FOUND_NOT_CONFIRMED: Opened $targetAppLabel for '$label', but active audio playback could not be verified (state=${status.stateLabel}).$extra Do NOT claim the song is playing; tell the user honestly what happened and ask if they want you to retry or check Settings permissions."
            )
        }
    }
}

class MusicExecutionEngine(
    private val context: Context,
    private val prefs: Prefs
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Volatile
    var lastVerificationSummary: String = "No music command run yet"
        private set

    fun playMusic(
        query: String,
        title: String = "",
        artist: String = "",
        appPreference: String = ""
    ): AgentActionResult {
        val combined = MusicIntentHelper.buildCombinedQuery(query, title, artist)
        if (combined.isBlank()) {
            return AgentActionResult(false, "APPS", "Missing song", "Please provide a song title or query.")
        }

        // 1. Search metadata to resolve exact track + artist
        val candidates = searchTrackMetadata(combined)
        val (selected, ambiguous) = MusicIntentHelper.selectBestOrAmbiguous(combined, candidates)
        if (selected == null && ambiguous.isNotEmpty()) {
            val choices = ambiguous.mapIndexed { idx, c -> "${idx + 1}. ${c.title} by ${c.artist}" }
                .joinToString("\n")
            lastVerificationSummary = "Ambiguous results for '$combined'"
            return AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "Choose song",
                toolResponse = "AMBIGUOUS_RESULTS: Multiple songs matched '$combined'. Ask the user which one they meant:\n$choices"
            )
        }

        val finalTitle = selected?.title?.ifBlank { title.ifBlank { combined } } ?: title.ifBlank { combined }
        val finalArtist = selected?.artist?.ifBlank { artist } ?: artist
        val searchString = if (finalArtist.isNotBlank() && !finalTitle.contains(finalArtist, true)) {
            "$finalTitle $finalArtist"
        } else {
            finalTitle
        }

        // 2. Choose installed target music app
        val resolvedPlayer = resolveMusicPlayerPackage(appPreference)
        val targetPkg = resolvedPlayer?.first
        val targetLabel = resolvedPlayer?.second ?: "Music App"

        // 3. Launch actual music app + execute play intent
        val launched = launchMusicPlayIntent(searchString, finalTitle, finalArtist, targetPkg)
        if (!launched) {
            lastVerificationSummary = "No music app available for '$finalTitle'"
            return AgentActionResult(
                false,
                "APPS",
                "No music app",
                "Could not find an installed music player (Spotify, YouTube Music, Apple Music, etc.) on this device."
            )
        }

        // 4. Verify initial auto-play OR actively tap search result / Play button via Accessibility
        val (status, accNote) = executeAndVerifyWithAccessibility(
            expectedPkg = targetPkg,
            title = finalTitle,
            artist = finalArtist
        )
        lastVerificationSummary =
            "${if (status.verifiedPlaying) "PLAYING" else "UNVERIFIED"}: $finalTitle ($targetLabel, ${status.stateLabel})"
        prefs.appendActionLog("Music", lastVerificationSummary)

        return MusicIntentHelper.formatVerificationMessage(
            resolvedTitle = finalTitle,
            resolvedArtist = finalArtist,
            targetAppLabel = targetLabel,
            status = status,
            automationNote = accNote
        )
    }

    fun controlMusic(command: String, value: Int = -1): AgentActionResult {
        val cmd = command.trim().lowercase(Locale.US)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val activeControllers = getActiveMediaControllers()
        val primary = activeControllers.firstOrNull()

        return when (cmd) {
            "status" -> {
                val st = readCurrentPlaybackStatus(null)
                lastVerificationSummary = "Status: ${st.stateLabel} | ${st.trackTitle.ifBlank { "No track" }}"
                AgentActionResult(
                    st.verifiedPlaying,
                    "APPS",
                    st.stateLabel,
                    "Media status: state=${st.stateLabel}, playing=${st.verifiedPlaying}, track='${st.trackTitle}', artist='${st.trackArtist}', app=${st.appPackage}"
                )
            }
            "pause" -> {
                primary?.transportControls?.pause()
                    ?: dispatchMediaKey(audioManager, KeyEvent.KEYCODE_MEDIA_PAUSE)
                SystemClock.sleep(350L)
                val st = readCurrentPlaybackStatus(null)
                lastVerificationSummary = "Pause -> ${st.stateLabel}"
                AgentActionResult(!st.verifiedPlaying, "APPS", "Music Paused", "Paused playback (state=${st.stateLabel}).")
            }
            "play", "resume" -> {
                primary?.transportControls?.play()
                    ?: dispatchMediaKey(audioManager, KeyEvent.KEYCODE_MEDIA_PLAY)
                val st = pollAndVerifyPlayback(primary?.packageName)
                lastVerificationSummary = "Resume -> ${st.stateLabel}"
                AgentActionResult(
                    st.verifiedPlaying,
                    "APPS",
                    if (st.verifiedPlaying) "Playing" else "Play sent",
                    if (st.verifiedPlaying) "Playback resumed (${st.trackTitle.ifBlank { "active media" }})."
                    else "Sent play command, but playback could not be verified active (state=${st.stateLabel})."
                )
            }
            "next", "skip" -> {
                primary?.transportControls?.skipToNext()
                    ?: dispatchMediaKey(audioManager, KeyEvent.KEYCODE_MEDIA_NEXT)
                SystemClock.sleep(500L)
                val st = readCurrentPlaybackStatus(null)
                AgentActionResult(true, "APPS", "Next track", "Skipped to next track (${st.trackTitle.ifBlank { st.stateLabel }}).")
            }
            "previous", "prev", "back" -> {
                primary?.transportControls?.skipToPrevious()
                    ?: dispatchMediaKey(audioManager, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                SystemClock.sleep(500L)
                val st = readCurrentPlaybackStatus(null)
                AgentActionResult(true, "APPS", "Previous track", "Returned to previous track (${st.trackTitle.ifBlank { st.stateLabel }}).")
            }
            "volume_up" -> {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                AgentActionResult(true, "APPS", "Volume $cur/$max", "Increased media volume to $cur/$max.")
            }
            "volume_down" -> {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                AgentActionResult(true, "APPS", "Volume $cur/$max", "Decreased media volume to $cur/$max.")
            }
            "set_volume" -> {
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val pct = value.coerceIn(0, 100)
                val targetVol = (max * (pct / 100f)).toInt().coerceIn(0, max)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, AudioManager.FLAG_SHOW_UI)
                AgentActionResult(true, "APPS", "Volume $pct%", "Set media volume to $pct% ($targetVol/$max).")
            }
            "open_player" -> {
                val pkg = primary?.packageName ?: resolveMusicPlayerPackage("")?.first
                if (pkg != null) {
                    val launch = context.packageManager.getLaunchIntentForPackage(pkg)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launch != null) {
                        context.startActivity(launch)
                        return AgentActionResult(true, "APPS", "Opened player", "Opened music application ($pkg).")
                    }
                }
                AgentActionResult(false, "APPS", "No player", "Could not find music player to open.")
            }
            else -> AgentActionResult(false, "APPS", "Unknown media cmd", "Unsupported music command: $command")
        }
    }

    private fun searchTrackMetadata(query: String): List<MusicCandidate> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val req = Request.Builder()
                .url("https://itunes.apple.com/search?term=$encoded&entity=song&limit=5")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string().orEmpty()
                val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val title = obj.optString("trackName", "").trim()
                        val artist = obj.optString("artistName", "").trim()
                        val album = obj.optString("collectionName", "").trim()
                        if (title.isNotBlank()) {
                            add(MusicCandidate(title, artist, album))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun resolveMusicPlayerPackage(appPref: String): Pair<String, String>? {
        val pm = context.packageManager
        val prefClean = appPref.trim().lowercase(Locale.US)
        if (prefClean.isNotBlank() && prefClean != "auto") {
            MusicIntentHelper.KNOWN_MUSIC_PACKAGES.firstOrNull { (pkg, label) ->
                label.lowercase(Locale.US).contains(prefClean) || pkg.contains(prefClean)
            }?.let { (pkg, label) ->
                if (isPackageInstalled(pm, pkg)) return pkg to label
            }
        }

        // Check if a music player is already running an active media session
        getActiveMediaControllers().firstOrNull()?.let { ctrl ->
            val pkg = ctrl.packageName
            val knownLabel = MusicIntentHelper.KNOWN_MUSIC_PACKAGES.firstOrNull { it.first == pkg }?.second ?: pkg
            return pkg to knownLabel
        }

        // Prefer dedicated music apps (Spotify, YouTube Music, Apple Music, etc.)
        for ((pkg, label) in MusicIntentHelper.KNOWN_MUSIC_PACKAGES) {
            if (isPackageInstalled(pm, pkg)) {
                return pkg to label
            }
        }

        // Otherwise inspect any app registered to handle MEDIA_PLAY_FROM_SEARCH
        val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
        val handlers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(searchIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(searchIntent, 0)
        }
        val first = handlers.firstOrNull()?.activityInfo?.packageName
        if (!first.isNullOrBlank()) {
            return first to (handlers.first().loadLabel(pm)?.toString() ?: first)
        }
        return null
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return try {
            pm.getLaunchIntentForPackage(packageName) != null
        } catch (_: Exception) {
            false
        }
    }

    private fun launchMusicPlayIntent(
        searchString: String,
        title: String,
        artist: String,
        targetPkg: String?
    ): Boolean {
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
            putExtra(MediaStore.EXTRA_MEDIA_TITLE, title)
            if (artist.isNotBlank()) putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
            putExtra(SearchManager.QUERY, searchString)
            if (!targetPkg.isNullOrBlank()) setPackage(targetPkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val startedPlayIntent = try {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
        if (startedPlayIntent) return true

        // Clean deep-link fallback if package doesn't expose MEDIA_PLAY_FROM_SEARCH directly
        val encoded = URLEncoder.encode(searchString, "UTF-8")
        val fallbackUri = when (targetPkg) {
            "com.spotify.music" -> Uri.parse("spotify:search:$encoded")
            "com.google.android.apps.youtube.music" -> Uri.parse("https://music.youtube.com/search?q=$encoded")
            else -> Uri.parse("https://music.youtube.com/search?q=$encoded")
        }
        return try {
            val viewIntent = Intent(Intent.ACTION_VIEW, fallbackUri).apply {
                if (!targetPkg.isNullOrBlank()) setPackage(targetPkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(viewIntent)
            true
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=$encoded"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun executeAndVerifyWithAccessibility(
        expectedPkg: String?,
        title: String,
        artist: String
    ): Pair<MusicPlaybackStatus, String> {
        // First brief poll in case MEDIA_PLAY_FROM_SEARCH immediately auto-started playback
        repeat(3) {
            SystemClock.sleep(320L)
            val st = readCurrentPlaybackStatus(expectedPkg, title)
            if (st.verifiedPlaying) return st to "Auto-played directly"
        }

        val acc = YueAccessibilityService.instance
        if (acc == null) {
            val st = pollAndVerifyPlayback(expectedPkg, title)
            val note = if (YueAccessibilityService.isEnabled(context)) {
                "Accessibility enabled in Settings but service not bound yet"
            } else {
                "Screen Control Accessibility is Off so search results could not be auto-tapped"
            }
            return st to note
        }

        // Give the opened player's search page a moment to populate result rows
        SystemClock.sleep(750L)
        YueAccessibilityService.notifyStep("Selecting track: $title")
        val (rowClicked, rowMsg) = acc.clickMusicSearchResult(title, artist, expectedPkg)

        if (rowClicked) {
            repeat(3) {
                SystemClock.sleep(430L)
                val st = readCurrentPlaybackStatus(expectedPkg, title)
                if (st.verifiedPlaying) return st to rowMsg
            }
            // If tapping opened an album/song sheet, try tapping an explicit "Play" button once
            val (playClicked, playMsg) = acc.clickByTarget("Play")
            if (playClicked) {
                repeat(3) {
                    SystemClock.sleep(400L)
                    val st = readCurrentPlaybackStatus(expectedPkg, title)
                    if (st.verifiedPlaying) return st to "$rowMsg -> $playMsg"
                }
            }
            val finalSt = readCurrentPlaybackStatus(expectedPkg, title)
            return finalSt to "$rowMsg (Play tap=${if (playClicked) playMsg else "not needed/not found"})"
        }

        // Direct fallback to any visible Play button before giving up
        val (directPlay, directMsg) = acc.clickByTarget("Play")
        if (directPlay) {
            repeat(3) {
                SystemClock.sleep(420L)
                val st = readCurrentPlaybackStatus(expectedPkg, title)
                if (st.verifiedPlaying) return st to directMsg
            }
        }
        val finalSt = readCurrentPlaybackStatus(expectedPkg, title)
        return finalSt to rowMsg
    }

    private fun pollAndVerifyPlayback(expectedPkg: String?, expectedTitle: String = ""): MusicPlaybackStatus {
        repeat(4) { attempt ->
            SystemClock.sleep(320L)
            val status = readCurrentPlaybackStatus(expectedPkg, expectedTitle)
            if (status.verifiedPlaying) return status
            // On attempt 2, if NotificationListener sees a matching paused controller, try transport play
            if (attempt == 2) {
                val ctrl = getActiveMediaControllers().firstOrNull {
                    (expectedPkg.isNullOrBlank() || it.packageName == expectedPkg) &&
                        it.packageName != context.packageName
                }
                if (ctrl != null && ctrl.playbackState?.state != PlaybackState.STATE_PLAYING) {
                    try {
                        ctrl.transportControls.play()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return readCurrentPlaybackStatus(expectedPkg, expectedTitle)
    }

    private fun readCurrentPlaybackStatus(expectedPkg: String?, expectedTitle: String = ""): MusicPlaybackStatus {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val isAudioActive = audioManager.isMusicActive
        val yueSpeakingNow = AudioEngine.isAnyYueOutputActive()
        val accPauseUi = YueAccessibilityService.instance?.hasVisiblePlaybackPauseControl(expectedTitle) == true

        val controllers = getActiveMediaControllers().filter { it.packageName != context.packageName }
        val matched = controllers.firstOrNull {
            expectedPkg.isNullOrBlank() || it.packageName == expectedPkg
        } ?: controllers.firstOrNull()

        if (matched != null) {
            val state = matched.playbackState?.state ?: PlaybackState.STATE_NONE
            val meta = matched.metadata
            val track = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            val playing = MusicIntentHelper.evaluateExternalPlayback(
                controllerPackage = matched.packageName,
                ownPackage = context.packageName,
                playbackState = state,
                isAudioManagerMusicActive = isAudioActive,
                isYueVoiceOutputActive = yueSpeakingNow,
                hasAccPauseUi = accPauseUi
            )
            val stateName = when (state) {
                PlaybackState.STATE_PLAYING -> "STATE_PLAYING"
                PlaybackState.STATE_BUFFERING -> "STATE_BUFFERING"
                PlaybackState.STATE_PAUSED -> "STATE_PAUSED"
                PlaybackState.STATE_STOPPED -> "STATE_STOPPED"
                else -> "STATE_$state"
            }
            return MusicPlaybackStatus(
                verifiedPlaying = playing,
                appPackage = matched.packageName,
                trackTitle = track,
                trackArtist = artist,
                stateLabel = stateName
            )
        }

        val notifEnabled = YueNotificationListener.isEnabled(context)
        val verifiedFallback = MusicIntentHelper.evaluateExternalPlayback(
            controllerPackage = null,
            ownPackage = context.packageName,
            playbackState = null,
            isAudioManagerMusicActive = isAudioActive,
            isYueVoiceOutputActive = yueSpeakingNow,
            hasAccPauseUi = accPauseUi
        )
        return MusicPlaybackStatus(
            verifiedPlaying = verifiedFallback,
            appPackage = expectedPkg ?: "AudioManager",
            trackTitle = if (verifiedFallback) expectedTitle else "",
            trackArtist = "",
            stateLabel = when {
                verifiedFallback -> "AUDIO_ACTIVE + UI Pause Confirmed"
                yueSpeakingNow -> "UNVERIFIED (Yue voice output active)"
                !notifEnabled -> "NOT_VERIFIED (Enable Notification Access for MediaSession verification)"
                else -> "NOT_PLAYING"
            }
        )
    }

    private fun getActiveMediaControllers(): List<MediaController> {
        if (!YueNotificationListener.isEnabled(context)) return emptyList()
        return try {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(context, YueNotificationListener::class.java)
            msm.getActiveSessions(comp)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun dispatchMediaKey(audioManager: AudioManager, keyCode: Int) {
        try {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
        } catch (_: Exception) {
        }
    }
}
