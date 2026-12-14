package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fork: video/audio facts read from the Matroska header for the badges of the prepared link. */
class ForkHeadMediaTest {

    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    private fun element(id: ByteArray, body: ByteArray) = id + bytes(0x80 or body.size) + body

    private fun bigElement(id: ByteArray, body: ByteArray) =
        id + bytes(0x40 or (body.size shr 8), body.size and 0xFF) + body

    private fun uint2(v: Int) = bytes(v shr 8, v and 0xFF)

    private fun video(
        codec: String,
        width: Int,
        height: Int,
        transfer: Int? = null,
        bits: Int? = null,
        dolbyVision: Boolean = false
    ): ByteArray {
        var colour = ByteArray(0)
        if (bits != null) colour += element(bytes(0x55, 0xB2), bytes(bits))
        if (transfer != null) colour += element(bytes(0x55, 0xBA), bytes(transfer))
        var videoBody = element(bytes(0xB0), uint2(width)) + element(bytes(0xBA), uint2(height))
        if (colour.isNotEmpty()) videoBody += element(bytes(0x55, 0xB0), colour)
        var body = element(bytes(0x83), bytes(1)) +
            element(bytes(0x86), codec.toByteArray()) +
            element(bytes(0xE0), videoBody)
        if (dolbyVision) {
            body += element(bytes(0x41, 0xE4), element(bytes(0x41, 0xE7), "dvcC".toByteArray()))
        }
        return element(bytes(0xAE), body)
    }

    private fun audio(codec: String, channels: Int, language: String) = element(
        bytes(0xAE),
        element(bytes(0x83), bytes(2)) +
            element(bytes(0x86), codec.toByteArray()) +
            element(bytes(0x22, 0xB5, 0x9C), language.toByteArray()) +
            element(bytes(0xE1), element(bytes(0x9F), bytes(channels)))
    )

    private fun file(vararg tracks: ByteArray): ByteArray {
        val tracksBody = tracks.fold(ByteArray(0)) { acc, t -> acc + t }
        return bytes(0x1A, 0x45, 0xDF, 0xA3, 0x80) +
            bytes(0x18, 0x53, 0x80, 0x67, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) +
            element(bytes(0x15, 0x49, 0xA9, 0x66), ByteArray(10)) +
            bigElement(bytes(0x16, 0x54, 0xAE, 0x6B), tracksBody) + ByteArray(50)
    }

    @Test
    fun dolbyVisionHdr10WithItalianTrueHd() {
        val media = ForkStreamIndex.mkvMedia(
            file(
                video("V_MPEGH/ISO/HEVC", 3840, 2160, transfer = 16, bits = 10, dolbyVision = true),
                audio("A_EAC3", 6, "eng"),
                audio("A_TRUEHD", 8, "ita"),
            )
        )!!
        assertEquals(listOf("DV", "HDR10"), media.info.hdr)
        assertTrue(media.trustRange)
        assertFalse(media.sdr)
        val text = ForkStreamIndex.headerBadgeTexts(media, listOf("Movie.2160p.BluRay.REMUX.DV.TrueHD.Atmos.7.1.mkv")).joinToString(" ")
        assertTrue(text, text.contains("2160p"))
        assertTrue(text, text.contains("HEVC"))
        assertTrue(text, text.contains("Dolby Vision"))
        assertTrue(text, text.contains("TrueHD"))
        assertTrue(text, text.contains("7.1"))
        assertTrue(text, text.contains("Atmos")) // TrueHD confirmed, Atmos from the name
        assertFalse(text, text.contains("DD+"))
    }

    @Test
    fun explicitBt709IsSdr() {
        val media = ForkStreamIndex.mkvMedia(
            file(video("V_MPEG4/ISO/AVC", 1920, 1080, transfer = 1), audio("A_AC3", 6, "ita"))
        )!!
        assertTrue(media.sdr)
        assertTrue(media.trustRange)
        val text = ForkStreamIndex.headerBadgeTexts(media, emptyList()).joinToString(" ")
        assertTrue(text, text.contains("1080p"))
        assertTrue(text, text.contains("H.264"))
        assertTrue(text, text.contains(" SDR"))
        assertTrue(text, text.contains("5.1"))
    }

    @Test
    fun silentColourDoesNotDecideHdr() {
        val media = ForkStreamIndex.mkvMedia(
            file(video("V_MPEGH/ISO/HEVC", 3840, 1600), audio("A_EAC3", 6, "ita"))
        )!!
        assertFalse(media.trustRange)
        assertFalse(media.sdr)
        assertTrue(media.info.hdr.isEmpty())
        val text = ForkStreamIndex.headerBadgeTexts(media, listOf("Movie.2160p.WEB-DL.DDP5.1.Atmos.HDR.mkv")).joinToString(" ")
        assertTrue(text, text.contains("4K")) // 3840 wide, cropped height
        assertFalse(text, text.contains("SDR"))
        assertTrue(text, text.contains("Atmos"))
    }

    @Test
    fun dtsIsLeftToTheName() {
        val media = ForkStreamIndex.mkvMedia(
            file(video("V_MPEGH/ISO/HEVC", 3840, 2160, transfer = 16), audio("A_DTS", 8, "ita"))
        )!!
        assertNull(media.info.audioCodec)
        assertNull(media.info.audioChannels)
    }

    @Test
    fun nullWithoutVideoOrWhenNotMatroska() {
        assertNull(ForkStreamIndex.mkvMedia(file(audio("A_AC3", 2, "ita"))))
        assertNull(ForkStreamIndex.mkvMedia(bytes(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70)))
    }
}
