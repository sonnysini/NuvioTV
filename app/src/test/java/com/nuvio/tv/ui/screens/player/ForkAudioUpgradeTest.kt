package com.nuvio.tv.ui.screens.player

import androidx.media3.common.MimeTypes
import com.nuvio.tv.ui.screens.player.ForkAudioUpgrade.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForkAudioUpgradeTest {
    private fun c(i: Int, lang: String?, mime: String, ch: Int = 6, ok: Boolean = true, sel: Boolean = false) =
        Candidate(i, lang, mime, ch, ok, sel)

    @Test
    fun odisseaPicksEac3OverFirstAc3() {
        // AC3 5.1 iTA (selected), E-AC3 5.1 iTA, DTS eng, AC3 eng
        val tracks = listOf(
            c(0, "it", MimeTypes.AUDIO_AC3, sel = true),
            c(1, "it", MimeTypes.AUDIO_E_AC3),
            c(2, "en", MimeTypes.AUDIO_DTS),
            c(3, "en", MimeTypes.AUDIO_AC3)
        )
        assertEquals(1, ForkAudioUpgrade.pick(tracks))
    }

    @Test
    fun neverChangesLanguage() {
        val tracks = listOf(c(0, "it", MimeTypes.AUDIO_AC3, sel = true), c(1, "en", MimeTypes.AUDIO_TRUEHD))
        assertNull(ForkAudioUpgrade.pick(tracks))
    }

    @Test
    fun skipsUnsupportedAndFewerChannels() {
        val tracks = listOf(
            c(0, "it", MimeTypes.AUDIO_AC3, sel = true),
            c(1, "it", MimeTypes.AUDIO_TRUEHD, ok = false),
            c(2, "it", MimeTypes.AUDIO_E_AC3, ch = 2)
        )
        assertNull(ForkAudioUpgrade.pick(tracks))
    }

    @Test
    fun keepsBestAlreadySelectedAndPrefersHighestRank() {
        assertNull(ForkAudioUpgrade.pick(listOf(c(0, "it", MimeTypes.AUDIO_E_AC3, sel = true), c(1, "it", MimeTypes.AUDIO_AC3))))
        val tracks = listOf(
            c(0, "it", MimeTypes.AUDIO_AC3, sel = true),
            c(1, "it", MimeTypes.AUDIO_E_AC3),
            c(2, "it", MimeTypes.AUDIO_TRUEHD, ch = 8)
        )
        assertEquals(2, ForkAudioUpgrade.pick(tracks))
    }

    @Test
    fun threeLetterAndTwoLetterCodesMatch() {
        val tracks = listOf(c(0, "ita", MimeTypes.AUDIO_AC3, sel = true), c(1, "it", MimeTypes.AUDIO_E_AC3))
        assertEquals(1, ForkAudioUpgrade.pick(tracks))
    }
}
