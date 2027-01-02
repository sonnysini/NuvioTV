package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.screens.player.ForkLanguageRules.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class ForkLanguageRulesTest {

    private fun track(language: String?, name: String = "", forced: Boolean = false) =
        TrackInfo(index = 0, name = name, language = language, isForced = forced)

    private fun verdict(
        audio: List<TrackInfo>,
        subs: List<TrackInfo> = emptyList(),
        addon: List<String> = emptyList(),
        loading: Boolean = false,
        anime: Boolean = false,
        onlyItalian: Boolean = false
    ) = ForkLanguageRules.verdict(audio, subs, addon, loading, anime, sourceOnlyItalian = onlyItalian)

    @Test
    fun `films need an Italian audio track`() {
        assertEquals(Verdict.OK, verdict(listOf(track("en"), track("it"))))
        assertEquals(Verdict.OK, verdict(listOf(track("ita"))))
        assertEquals(Verdict.OK, verdict(listOf(track("it-IT"))))
        assertEquals(Verdict.OK, verdict(listOf(track(null, name = "Italiano AC3"))))
        // The "MULTi 🇮🇹" that was English only.
        assertEquals(Verdict.MISSING, verdict(listOf(track("en"), track("eng"))))
        // Italian subtitles do not make up for the audio outside anime.
        assertEquals(Verdict.MISSING, verdict(listOf(track("en")), subs = listOf(track("it"))))
    }

    @Test
    fun `unlabelled audio is only a maybe`() {
        // Seen 29/11/2026: a single "und" track that was English.
        assertEquals(Verdict.MAYBE, verdict(listOf(track("und"))))
        assertEquals(Verdict.MAYBE, verdict(listOf(track(null), track("en"))))
        assertEquals(Verdict.OK, verdict(listOf(track("und"), track("ita"))))
        // Anime: unlabelled audio with Italian subtitles is a maybe, without them a miss.
        assertEquals(Verdict.MAYBE, verdict(listOf(track("und")), addon = listOf("ita"), anime = true))
        assertEquals(Verdict.MISSING, verdict(listOf(track("und")), anime = true))
    }

    @Test
    fun `unlabelled audio passes when the source declares only Italian`() {
        // VixSrc, StreamingCommunity...: Italian sites whose tracks carry no language.
        assertEquals(Verdict.OK, verdict(listOf(track("und")), onlyItalian = true))
        assertEquals(Verdict.OK, verdict(listOf(track(null), track(null)), onlyItalian = true))
        assertEquals(Verdict.OK, verdict(listOf(track("und")), anime = true, onlyItalian = true))
        // A declared foreign language is still a miss.
        assertEquals(Verdict.MISSING, verdict(listOf(track("en")), onlyItalian = true))
    }

    @Test
    fun `only a manifest naming Italian alone is trusted`() {
        assertEquals(true, ForkLanguageRules.declaresOnlyItalian(listOf("it")))
        assertEquals(true, ForkLanguageRules.declaresOnlyItalian(listOf("it", "ITA")))
        assertEquals(false, ForkLanguageRules.declaresOnlyItalian(listOf("it", "en")))
        assertEquals(false, ForkLanguageRules.declaresOnlyItalian(listOf("it", "ja")))
        assertEquals(false, ForkLanguageRules.declaresOnlyItalian(emptyList()))
    }

    @Test
    fun `anime pass with Japanese audio and Italian subtitles`() {
        val jpn = listOf(track("jpn"), track("eng"))
        assertEquals(Verdict.OK, verdict(jpn, subs = listOf(track("ita")), anime = true))
        assertEquals(Verdict.OK, verdict(jpn, addon = listOf("ita"), anime = true))
        assertEquals(Verdict.OK, verdict(listOf(track("it")), anime = true))
        // Forced Italian subtitles only cover signs.
        assertEquals(Verdict.MISSING, verdict(jpn, subs = listOf(track("it", forced = true)), anime = true))
        assertEquals(Verdict.MISSING, verdict(jpn, subs = listOf(track("en")), anime = true))
        // English dub only.
        assertEquals(Verdict.MISSING, verdict(listOf(track("en")), addon = listOf("ita"), anime = true))
    }

    @Test
    fun `anime wait for the add-on subtitles still loading`() {
        assertEquals(Verdict.WAIT_FOR_ADDON_SUBTITLES, verdict(listOf(track("ja")), loading = true, anime = true))
    }
}
