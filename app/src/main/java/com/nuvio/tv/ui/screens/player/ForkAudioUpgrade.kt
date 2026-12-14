@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

// Fork feature (sonnysini): among audio tracks in the language the player already picked, start the
// best codec (TrueHD / DTS-HD > E-AC-3 > DTS > AC-3 > AAC) instead of the first one. Media3 breaks a tie
// (same language, default flag, channels, bitrate) on track order, so "AC3 5.1 iTA" listed before
// "E-AC3 5.1 iTA" won. Runs once per stream, never over a track chosen or remembered by the user,
// never to a track the device cannot play and never to fewer channels.

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.Util

internal object ForkAudioUpgrade {
    private const val TAG = "ForkAudio"

    @Volatile private var handledStreamUrl: String? = null

    /** Higher is better; 0 = unknown codec, never chosen over a known one. */
    fun codecRank(mime: String?): Int = when (mime) {
        MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_X -> 5
        MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_AC4 -> 4
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_EXPRESS -> 3
        MimeTypes.AUDIO_AC3 -> 2
        MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_FLAC -> 1
        else -> 0
    }

    data class Candidate(val uiIndex: Int, val language: String?, val mime: String?, val channels: Int, val supported: Boolean, val selected: Boolean)

    /** Ui index of the track to switch to, or null to keep the current one. Ties keep the earlier track. */
    fun pick(tracks: List<Candidate>): Int? {
        val current = tracks.firstOrNull { it.selected } ?: return null
        val lang = current.language?.let(Util::normalizeLanguageCode)
        val currentRank = codecRank(current.mime)
        var best: Candidate? = null
        for (t in tracks) {
            if (t.selected || !t.supported) continue
            if (t.language?.let(Util::normalizeLanguageCode) != lang) continue
            if (current.channels > 0 && t.channels in 1 until current.channels) continue
            val rank = codecRank(t.mime)
            if (rank <= currentRank) continue
            if (best == null || rank > codecRank(best.mime)) best = t
        }
        return best?.uiIndex
    }

    fun maybeUpgrade(controller: PlayerRuntimeController, tracks: Tracks) {
        // Once per stream of this player (a new player on the same link starts over).
        val url = "${System.identityHashCode(controller)}|${controller.currentStreamUrl}"
        if (url == handledStreamUrl) return
        if (controller.isUsingMpvEngine()) return
        val player = controller._exoPlayer ?: return
        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.isEmpty()) return
        if (audioGroups.none { it.isSelected }) return // not decided yet, wait for the next update
        handledStreamUrl = url

        // A choice of the user (remembered or pending after an engine switch) always wins.
        if (controller.persistedTrackPreference?.audio != null || controller.pendingEngineSwitchTrackPreference != null) {
            Log.i(TAG, "SKIP user preference")
            return
        }
        val overrides = player.trackSelectionParameters.overrides
        if (audioGroups.any { overrides.containsKey(it.mediaTrackGroup) }) {
            Log.i(TAG, "SKIP override already set")
            return
        }

        val candidates = ArrayList<Candidate>()
        audioGroups.forEach { g ->
            for (i in 0 until g.length) {
                val f: Format = g.getTrackFormat(i)
                candidates += Candidate(
                    uiIndex = candidates.size,
                    language = f.language,
                    mime = f.sampleMimeType,
                    channels = f.channelCount.takeIf { it != Format.NO_VALUE } ?: 0,
                    supported = g.isTrackSupported(i),
                    selected = g.isTrackSelected(i)
                )
            }
        }
        val target = pick(candidates)
        val current = candidates.firstOrNull { it.selected }
        if (target == null) {
            Log.i(TAG, "KEEP ${current?.mime} ${current?.language} (${candidates.size} tracks)")
            return
        }
        val chosen = candidates[target]
        Log.i(TAG, "UPGRADE ${current?.mime} -> ${chosen.mime} lang=${chosen.language} index=$target")
        controller.selectAudioTrack(target)
    }
}
