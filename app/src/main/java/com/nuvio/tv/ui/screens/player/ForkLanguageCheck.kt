package com.nuvio.tv.ui.screens.player

import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fork (sonnysini): checks the real audio tracks of an auto-selected source.
 *
 * Addon language labels are often wrong (a "MULTi 🇮🇹" release that is English only), so once the
 * player knows the tracks of a source that auto source selection picked, the file must have an
 * Italian audio track; an anime may instead have Japanese audio with Italian subtitles (embedded or
 * from a subtitle add-on). Otherwise the next matching source plays, up to [MAX_FILES] files in
 * all; when none passes, the first one plays anyway with a notice.
 *
 * Only auto-selected sources are checked: a source the user picked by hand always plays.
 */
internal class ForkLanguageCheckState {
    /** Playback URL already judged, so each source is checked once. */
    var checkedUrl: String? = null
    /** First source that failed the check: played anyway when none passes. */
    var firstFailedUrl: String? = null
    var filesFailed = 0
    var gaveUp = false

    fun reset() {
        checkedUrl = null
        firstFailedUrl = null
        filesFailed = 0
        gaveUp = false
    }

    companion object {
        /** Files tried for one title before playing the first one anyway. */
        const val MAX_FILES = 3
    }
}

/** Pure rules, so they can be unit tested. */
internal object ForkLanguageRules {
    enum class Verdict { OK, MISSING, WAIT_FOR_ADDON_SUBTITLES }

    private val italianCodes = setOf("it", "ita", "italian", "italiano")
    private val japaneseCodes = setOf("ja", "jpn", "jp", "japanese")
    private val unknownCodes = setOf("", "und", "unk", "unknown", "mul", "mis", "zxx")

    private fun base(code: String?): String =
        code.orEmpty().trim().lowercase().substringBefore('-').substringBefore('_')

    fun isItalian(language: String?, name: String? = null): Boolean =
        base(language) in italianCodes ||
            (isUnknown(language) && name.orEmpty().contains("ital", ignoreCase = true))

    fun isJapanese(language: String?, name: String? = null): Boolean =
        base(language) in japaneseCodes ||
            (isUnknown(language) && name.orEmpty().let {
                it.contains("japan", ignoreCase = true) || it.contains("giappon", ignoreCase = true)
            })

    fun isUnknown(language: String?): Boolean = base(language) in unknownCodes

    /**
     * @param audio the file's audio tracks
     * @param subtitles the file's own subtitle tracks
     * @param addonSubtitleLanguages languages of the subtitles from add-ons (and the stream itself)
     * @param addonSubtitlesLoading the add-on subtitles are still being fetched
     */
    fun verdict(
        audio: List<TrackInfo>,
        subtitles: List<TrackInfo>,
        addonSubtitleLanguages: List<String>,
        addonSubtitlesLoading: Boolean,
        isAnime: Boolean
    ): Verdict {
        if (audio.any { isItalian(it.language, it.name) }) return Verdict.OK
        // A track with no language could be Italian: such a file is kept, not thrown away.
        val unlabelled = audio.any { isUnknown(it.language) && !isJapanese(it.language, it.name) }
        if (!isAnime) return if (unlabelled) Verdict.OK else Verdict.MISSING

        // Anime: Japanese (or unlabelled) audio with Italian subtitles is fine too.
        val japaneseOrUnknown = unlabelled || audio.any { isJapanese(it.language, it.name) }
        if (!japaneseOrUnknown) return Verdict.MISSING
        val italianSubs = subtitles.any { !it.isForced && isItalian(it.language, it.name) } ||
            addonSubtitleLanguages.any { isItalian(it) }
        return when {
            italianSubs -> Verdict.OK
            addonSubtitlesLoading -> Verdict.WAIT_FOR_ADDON_SUBTITLES
            else -> Verdict.MISSING
        }
    }
}

private data class ForkLanguageSnapshot(
    val audio: List<TrackInfo>,
    val subtitles: List<TrackInfo>,
    val addonSubtitleLanguages: List<String>,
    val addonSubtitlesLoading: Boolean
)

private const val LANG_TAG = "ForkLang"

/** Started once by the controller; follows the track lists of both engines. */
internal fun PlayerRuntimeController.observeForkLanguageCheck() {
    scope.launch {
        _uiState
            .map { state ->
                ForkLanguageSnapshot(
                    audio = state.audioTracks,
                    subtitles = state.subtitleTracks,
                    addonSubtitleLanguages = state.addonSubtitles.map { it.lang },
                    addonSubtitlesLoading = state.isLoadingAddonSubtitles
                )
            }
            .distinctUntilChanged()
            .collect { snapshot -> checkForkLanguage(snapshot) }
    }
}

private suspend fun PlayerRuntimeController.isForkAnime(): Boolean {
    val id = currentVideoId.orEmpty()
    if (id.startsWith("kitsu:") || id.startsWith("mal:") || id.startsWith("anilist:") || id.startsWith("anidb:")) {
        return true
    }
    metaFetchJob?.let { job -> withTimeoutOrNull(3_000L) { job.join() } }
    if (metaGenres.any { it.equals("anime", ignoreCase = true) }) return true
    val country = metaCountry.orEmpty()
    val fromJapan = country.contains("Japan", ignoreCase = true) ||
        country.contains("Giappone", ignoreCase = true) ||
        country.split(',', '/', ' ').any { it.trim().equals("JP", ignoreCase = true) }
    val animation = metaGenres.any {
        it.equals("animation", ignoreCase = true) || it.equals("animazione", ignoreCase = true)
    }
    return animation && fromJapan
}

private suspend fun PlayerRuntimeController.checkForkLanguage(snapshot: ForkLanguageSnapshot) {
    val state = forkLanguageCheck
    val url = currentStreamUrl
    if (state.gaveUp || url.isBlank() || url == state.checkedUrl) return
    // Only a source picked by auto source selection, and only when its fallback is on.
    if (!streamAutoPlayFallbackActive || url != autoSelectedSourceUrl) return
    if (snapshot.audio.isEmpty() || sourceFallbackJob?.isActive == true) return

    val isAnime = isForkAnime()
    if (currentStreamUrl != url) return
    val verdict = ForkLanguageRules.verdict(
        audio = snapshot.audio,
        subtitles = snapshot.subtitles,
        addonSubtitleLanguages = snapshot.addonSubtitleLanguages,
        addonSubtitlesLoading = snapshot.addonSubtitlesLoading,
        isAnime = isAnime
    )
    val audioLangs = snapshot.audio.joinToString(",") { it.language ?: "?" }
    if (verdict == ForkLanguageRules.Verdict.WAIT_FOR_ADDON_SUBTITLES) {
        Log.i(LANG_TAG, "WAIT anime audio=$audioLangs: waiting for add-on subtitles")
        return
    }
    state.checkedUrl = url
    if (verdict == ForkLanguageRules.Verdict.OK) {
        Log.i(LANG_TAG, "OK anime=$isAnime audio=$audioLangs")
        return
    }

    if (state.firstFailedUrl == null) state.firstFailedUrl = url
    state.filesFailed++
    Log.w(LANG_TAG, "MISSING anime=$isAnime audio=$audioLangs file ${state.filesFailed}/${ForkLanguageCheckState.MAX_FILES}")
    if (state.filesFailed >= ForkLanguageCheckState.MAX_FILES) {
        giveUpForkLanguage()
        return
    }
    val message = if (isAnime) {
        "Nessun audio italiano né sottotitoli italiani in questa fonte"
    } else {
        "Nessuna traccia audio italiana in questa fonte"
    }
    val started = tryFallbackToNextSourceAfterError(
        errorMessage = message,
        allowAfterFirstFrame = true,
        onExhausted = { giveUpForkLanguage() }
    )
    if (!started) giveUpForkLanguage()
}

/** No source passed: play the first one anyway and say so. */
private fun PlayerRuntimeController.giveUpForkLanguage() {
    val state = forkLanguageCheck
    state.gaveUp = true
    val first = state.firstFailedUrl
    Log.w(LANG_TAG, "GIVE UP after ${state.filesFailed} files, back to the first one")
    Toast.makeText(context, "Nessuna fonte con l'italiano: riproduco la prima", Toast.LENGTH_LONG).show()
    if (first != null && first != currentStreamUrl) {
        val stream = _uiState.value.sourceAllStreams.firstOrNull { it.getStreamUrl() == first }
        if (stream != null) {
            switchToSourceStream(stream)
            autoSelectedSourceUrl = currentStreamUrl
            return
        }
        Log.w(LANG_TAG, "first source not in the list any more, staying on the current one")
    }
    // The fallback may have shown its loading overlay over the playing file.
    _uiState.update { it.copy(showLoadingOverlay = false, isBuffering = false) }
}
