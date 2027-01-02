package com.nuvio.tv.ui.screens.player

import android.util.Log
import android.widget.Toast
import com.nuvio.tv.domain.model.scraperIdFromPluginBingeGroup
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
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
 * all. Audio with no language is only a "maybe": the search goes on for a declared Italian track,
 * and when none turns up the first "maybe" plays (else the first file), with a notice. Each step
 * is shown under the title on the loading screen. A plugin source whose manifest declares Italian as
 * its only content language is trusted instead: its audio with no language counts as Italian (the
 * Italian streaming sites never label their tracks).
 *
 * Only auto-selected sources are checked: a source the user picked by hand always plays.
 */
internal class ForkLanguageCheckState {
    /** Playback URL already judged, so each source is checked once. */
    var checkedUrl: String? = null
    /** First source that failed the check: played anyway when none passes. */
    var firstFailedUrl: String? = null
    /** First source whose audio had no language: preferred over [firstFailedUrl] when giving up. */
    var firstMaybeUrl: String? = null
    var filesFailed = 0
    var gaveUp = false

    fun reset() {
        checkedUrl = null
        firstFailedUrl = null
        firstMaybeUrl = null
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
    enum class Verdict { OK, MAYBE, MISSING, WAIT_FOR_ADDON_SUBTITLES }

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

    /** A plugin's manifest content languages name Italian and nothing else. */
    fun declaresOnlyItalian(contentLanguages: List<String>): Boolean =
        contentLanguages.isNotEmpty() && contentLanguages.all { base(it) in italianCodes }

    /**
     * @param audio the file's audio tracks
     * @param subtitles the file's own subtitle tracks
     * @param addonSubtitleLanguages languages of the subtitles from add-ons (and the stream itself)
     * @param addonSubtitlesLoading the add-on subtitles are still being fetched
     * @param sourceOnlyItalian the source declares Italian as its only language (see
     *   [declaresOnlyItalian]): audio with no language is then taken as Italian
     */
    fun verdict(
        audio: List<TrackInfo>,
        subtitles: List<TrackInfo>,
        addonSubtitleLanguages: List<String>,
        addonSubtitlesLoading: Boolean,
        isAnime: Boolean,
        sourceOnlyItalian: Boolean = false
    ): Verdict {
        if (audio.any { isItalian(it.language, it.name) }) return Verdict.OK
        // A track with no language may be Italian or not (seen: English): only a "maybe",
        // unless the source itself says it only has Italian.
        val unlabelled = audio.any { isUnknown(it.language) && !isJapanese(it.language, it.name) }
        if (unlabelled && sourceOnlyItalian) return Verdict.OK
        if (!isAnime) return if (unlabelled) Verdict.MAYBE else Verdict.MISSING

        // Anime: Japanese audio with Italian subtitles is fine too; unlabelled audio is a "maybe".
        val japanese = audio.any { isJapanese(it.language, it.name) }
        if (!japanese && !unlabelled) return Verdict.MISSING
        val italianSubs = subtitles.any { !it.isForced && isItalian(it.language, it.name) } ||
            addonSubtitleLanguages.any { isItalian(it) }
        return when {
            italianSubs -> if (japanese) Verdict.OK else Verdict.MAYBE
            addonSubtitlesLoading -> Verdict.WAIT_FOR_ADDON_SUBTITLES
            else -> Verdict.MISSING
        }
    }
}

/**
 * Fork: the check done before playback, on the tracks read from the first bytes of the file (see
 * [ForkStreamIndex.mkvTracks]). Only a sure "no Italian" counts: no Italian audio, no audio without
 * a language and no Japanese audio (an anime may still get Italian subtitles from an add-on).
 * Everything else is left to the check in the player.
 */
internal fun ForkLanguageRules.surelyMissingItalian(tracks: ForkStreamIndex.HeadTracks): Boolean {
    if (tracks.audio.isEmpty()) return false
    val verdict = verdict(tracks.audio, tracks.subtitles, emptyList(), false, isAnime = false)
    return verdict == ForkLanguageRules.Verdict.MISSING &&
        tracks.audio.none { isJapanese(it.language, it.name) }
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
    val sourceOnlyItalian = forkSourceDeclaresOnlyItalian()
    if (currentStreamUrl != url) return
    val verdict = ForkLanguageRules.verdict(
        audio = snapshot.audio,
        subtitles = snapshot.subtitles,
        addonSubtitleLanguages = snapshot.addonSubtitleLanguages,
        addonSubtitlesLoading = snapshot.addonSubtitlesLoading,
        isAnime = isAnime,
        sourceOnlyItalian = sourceOnlyItalian
    )
    val audioLangs = snapshot.audio.joinToString(",") { it.language ?: "?" } +
        if (sourceOnlyItalian) " source=it-only" else ""
    if (verdict == ForkLanguageRules.Verdict.WAIT_FOR_ADDON_SUBTITLES) {
        Log.i(LANG_TAG, "WAIT anime audio=$audioLangs: waiting for add-on subtitles")
        return
    }
    state.checkedUrl = url
    if (verdict == ForkLanguageRules.Verdict.OK) {
        Log.i(LANG_TAG, "OK anime=$isAnime audio=$audioLangs")
        setForkStatus(null)
        return
    }

    val maybe = verdict == ForkLanguageRules.Verdict.MAYBE
    if (state.firstFailedUrl == null) state.firstFailedUrl = url
    if (maybe && state.firstMaybeUrl == null) state.firstMaybeUrl = url
    state.filesFailed++
    Log.w(
        LANG_TAG,
        "${if (maybe) "MAYBE" else "MISSING"} anime=$isAnime audio=$audioLangs " +
            "file ${state.filesFailed}/${ForkLanguageCheckState.MAX_FILES}"
    )
    if (state.filesFailed >= ForkLanguageCheckState.MAX_FILES) {
        giveUpForkLanguage()
        return
    }
    val next = state.filesFailed + 1
    val total = ForkLanguageCheckState.MAX_FILES
    val reason = when {
        maybe -> "Audio senza lingua"
        isAnime -> "Né audio né sottotitoli in italiano"
        else -> "Niente audio italiano"
    }
    val status = "$reason · provo un'altra fonte ($next/$total)"
    val started = tryFallbackToNextSourceAfterError(
        errorMessage = status,
        allowAfterFirstFrame = true,
        onExhausted = { giveUpForkLanguage() }
    )
    if (started) setForkStatus(status) else giveUpForkLanguage()
}

/** The playing source is a plugin's whose manifest declares Italian as its only content language. */
private suspend fun PlayerRuntimeController.forkSourceDeclaresOnlyItalian(): Boolean {
    val scraperId = scraperIdFromPluginBingeGroup(currentStreamBingeGroup) ?: return false
    val scraper = runCatching {
        withTimeoutOrNull(1_000L) { pluginManager.scrapers.first() }
    }.getOrNull()?.firstOrNull { it.id == scraperId } ?: return false
    return ForkLanguageRules.declaresOnlyItalian(scraper.contentLanguage)
}

/** Text under the title on the loading screen; null gives it back to the player. */
private fun PlayerRuntimeController.setForkStatus(message: String?) {
    forkStatusClearJob?.cancel()
    _uiState.update { it.copy(forkStatusMessage = message) }
}

/** No source passed: play the first "maybe" (else the first file) and say so. */
private fun PlayerRuntimeController.giveUpForkLanguage() {
    val state = forkLanguageCheck
    state.gaveUp = true
    val target = state.firstMaybeUrl ?: state.firstFailedUrl
    val message = if (state.firstMaybeUrl != null) {
        "Nessuna fonte con l'italiano sicuro · riproduco quella con audio senza lingua"
    } else {
        "Nessuna fonte con l'italiano · riproduco la prima"
    }
    Log.w(LANG_TAG, "GIVE UP after ${state.filesFailed} files, maybe=${state.firstMaybeUrl != null}")
    if (target != null && target != currentStreamUrl) {
        val stream = _uiState.value.sourceAllStreams.firstOrNull { it.getStreamUrl() == target }
        if (stream != null) {
            switchToSourceStream(stream)
            autoSelectedSourceUrl = currentStreamUrl
            setForkStatus(message)
            clearForkStatusLater()
            return
        }
        Log.w(LANG_TAG, "source to go back to is not in the list any more, staying on the current one")
    }
    // Already playing (or nothing to go back to): the loading screen may be gone, so a toast too.
    setForkStatus(null)
    _uiState.update { it.copy(showLoadingOverlay = false, isBuffering = false) }
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

private fun PlayerRuntimeController.clearForkStatusLater() {
    forkStatusClearJob?.cancel()
    forkStatusClearJob = scope.launch {
        kotlinx.coroutines.delay(15_000L)
        _uiState.update { it.copy(forkStatusMessage = null) }
    }
}
