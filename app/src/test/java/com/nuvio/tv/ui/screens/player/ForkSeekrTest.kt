package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForkSeekrTest {
    private val base = "https://sprites.seekr.tv/27205/8888000/thumbnails.vtt?exp=1&sig=a"

    private val vtt = """
        WEBVTT

        00:00:00.000 --> 00:00:10.000
        https://sprites.seekr.tv/27205/8888000/sheet_000.jpg?exp=1&sig=a#xywh=0,0,320,180

        00:00:10.000 --> 00:00:20.000
        https://sprites.seekr.tv/27205/8888000/sheet_000.jpg?exp=1&sig=a#xywh=320,0,320,180

        01:00:00.000 --> 01:00:10.000
        sheet_003.jpg#xywh=2880,1620,320,180
    """.trimIndent()

    @Test
    fun parsesCuesAndResolvesRelativeSheets() {
        val cues = ForkSeekr.parseVtt(vtt, base)
        assertEquals(3, cues.size)
        assertEquals(10_000L, cues[1].startMs)
        assertEquals(320, cues[1].x)
        assertEquals(3_600_000L, cues[2].startMs)
        assertEquals("https://sprites.seekr.tv/27205/8888000/sheet_003.jpg", cues[2].sheetUrl)
        assertEquals(1620, cues[2].y)
    }

    @Test
    fun cueAtFindsTheTileForAPosition() {
        val track = ForkSeekr.Track(ForkSeekr.parseVtt(vtt, base))
        assertEquals(0, track.cueAt(5_000)!!.x)
        assertEquals(320, track.cueAt(10_000)!!.x)
        assertNull(track.cueAt(1_800_000))
        assertEquals(2880, track.cueAt(9_000_000)!!.x)
    }
}
