package com.uacompanion.riko

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import java.util.Locale

data class ScreenSnapshot(
    val accessibilityEnabled: Boolean,
    val accessibilityBound: Boolean,
    val foregroundPackage: String,
    val uiSummary: String,
    val activeMediaPackage: String,
    val activeMediaTitle: String,
    val activeMediaArtist: String,
    val activeMediaState: String,
    val isMusicAudioActive: Boolean,
    val screenCaptureState: ScreenReadingSessionState
)

/**
 * Unified screen & media context reader combining Accessibility UI hierarchy,
 * MediaSession playback telemetry, and MediaProjection capture session status.
 */
class ScreenContextProvider(
    private val context: Context,
    private val prefs: Prefs
) {
    fun captureSnapshot(): ScreenSnapshot {
        val accEnabled = YueAccessibilityService.isEnabled(context)
        val svc = YueAccessibilityService.instance
        val fgPkg = svc?.getForegroundPackage().orEmpty()
        val uiSummary = svc?.inspectScreenSummary().orEmpty()

        val controllers = getExternalMediaControllers()
        val activeCtrl = controllers.firstOrNull()
        val meta = activeCtrl?.metadata
        val pbState = activeCtrl?.playbackState?.state
        val stateLabel = when (pbState) {
            PlaybackState.STATE_PLAYING -> "STATE_PLAYING"
            PlaybackState.STATE_BUFFERING -> "STATE_BUFFERING"
            PlaybackState.STATE_PAUSED -> "STATE_PAUSED"
            PlaybackState.STATE_STOPPED -> "STATE_STOPPED"
            null -> "NONE"
            else -> "STATE_$pbState"
        }

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return ScreenSnapshot(
            accessibilityEnabled = accEnabled,
            accessibilityBound = svc != null,
            foregroundPackage = fgPkg,
            uiSummary = uiSummary,
            activeMediaPackage = activeCtrl?.packageName.orEmpty(),
            activeMediaTitle = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            activeMediaArtist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            activeMediaState = stateLabel,
            isMusicAudioActive = am.isMusicActive,
            screenCaptureState = ScreenCaptureManager.sessionState(prefs)
        )
    }

    fun getExternalMediaControllers(): List<MediaController> {
        if (!YueNotificationListener.isEnabled(context)) return emptyList()
        return try {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(context, YueNotificationListener::class.java)
            msm.getActiveSessions(comp).filter { it.packageName != context.packageName }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun isPackageForegrounded(expectedPkg: String): Boolean {
        if (expectedPkg.isBlank()) return false
        val fg = YueAccessibilityService.instance?.getForegroundPackage().orEmpty()
        return fg.equals(expectedPkg, ignoreCase = true)
    }

    fun formatStatusForApp(targetAppName: String, expectedPkg: String): String {
        val snap = captureSnapshot()
        val normPkg = expectedPkg.trim()
        val fgMatch = normPkg.isNotBlank() && snap.foregroundPackage.equals(normPkg, ignoreCase = true)
        return buildString {
            appendLine("Accessibility: enabled=${snap.accessibilityEnabled}, bound=${snap.accessibilityBound}")
            appendLine("Foreground App Package: ${snap.foregroundPackage.ifBlank { "unknown (Accessibility unbound)" }}")
            if (normPkg.isNotBlank()) {
                appendLine("Target '$targetAppName' ($normPkg) foregrounded: $fgMatch")
            }
            appendLine(
                "MediaSession: pkg=${snap.activeMediaPackage.ifBlank { "none" }}, " +
                    "state=${snap.activeMediaState}, track='${snap.activeMediaTitle}', audioActive=${snap.isMusicAudioActive}"
            )
            if (snap.uiSummary.isNotBlank()) {
                appendLine("\nVisible UI:\n${snap.uiSummary.take(1500)}")
            }
        }
    }
}
