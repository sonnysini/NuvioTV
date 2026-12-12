package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkHeadTracksTest {

    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    private fun element(id: ByteArray, body: ByteArray) = id + bytes(0x80 or body.size) + body

    private fun bigElement(id: ByteArray, body: ByteArray) =
        id + bytes(0x40 or (body.size shr 8), body.size and 0xFF) + body

    private fun track(type: Int, language: String?, ietf: String? = null, forced: Boolean = false): ByteArray {
        var body = element(bytes(0x83), bytes(type))
        if (language != null) body += element(bytes(0x22, 0xB5, 0x9C), language.toByteArray())
        if (ietf != null) body += element(bytes(0x22, 0xB5, 0x9D), ietf.toByteArray())
        if (forced) body += element(bytes(0x55, 0xAA), bytes(1))
        return element(bytes(0xAE), body)
    }

    // EBML header + Segment of unknown size + Info (skipped) + Tracks.
    private fun file(vararg tracks: ByteArray): ByteArray {
        val tracksBody = tracks.fold(ByteArray(0)) { acc, t -> acc + t }
        return bytes(0x1A, 0x45, 0xDF, 0xA3, 0x80) +
            bytes(0x18, 0x53, 0x80, 0x67, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) +
            element(bytes(0x15, 0x49, 0xA9, 0x66), ByteArray(10)) +
            bigElement(bytes(0x16, 0x54, 0xAE, 0x6B), tracksBody) + ByteArray(50)
    }

    @Test
    fun readsAudioAndSubtitleLanguages() {
        val head = file(
            track(1, "und"),
            track(2, "eng"),
            track(2, null, ietf = "it-IT"),
            track(17, "ita", forced = true),
        )
        val tracks = ForkStreamIndex.mkvTracks(head)!!
        assertEquals(listOf("eng", "it-IT"), tracks.audio.map { it.language })
        assertEquals(listOf("ita"), tracks.subtitles.map { it.language })
        assertTrue(tracks.subtitles.single().isForced)
    }

    @Test
    fun missingLanguageMeansEnglish() {
        val tracks = ForkStreamIndex.mkvTracks(file(track(2, null)))!!
        assertEquals("eng", tracks.audio.single().language)
    }

    @Test
    fun nullWhenCutOffOrNotMatroska() {
        val head = file(track(2, "eng"), track(2, "ita"))
        assertNull(ForkStreamIndex.mkvTracks(head.copyOf(40)))
        assertNull(ForkStreamIndex.mkvTracks(bytes(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70)))
    }

    private fun verdict(vararg audio: String, subs: List<String> = emptyList()) =
        ForkLanguageRules.surelyMissingItalian(
            ForkStreamIndex.HeadTracks(
                audio.mapIndexed { i, l -> TrackInfo(i, "", l) },
                subs.mapIndexed { i, l -> TrackInfo(i, "", l) }
            )
        )

    @Test
    fun onlyASureMissIsSkipped() {
        assertTrue(verdict("eng", "fre", subs = listOf("ita")))
        assertFalse(verdict("eng", "ita"))
        assertFalse(verdict("en", "it-IT"))
        assertFalse(verdict("eng", "und")) // maybe: left to the player
        assertFalse(verdict("jpn", "eng")) // anime may get Italian add-on subtitles
        assertFalse(verdict()) // no audio read: unknown
    }
}
