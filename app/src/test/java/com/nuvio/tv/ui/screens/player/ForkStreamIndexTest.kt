package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForkStreamIndexTest {

    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    private fun seek(id: ByteArray, position: Long): ByteArray {
        val pos = ByteArray(8) { (position shr (8 * (7 - it))).toByte() }
        val body = bytes(0x53, 0xAB, 0x80 or id.size) + id + bytes(0x53, 0xAC, 0x88) + pos
        return bytes(0x4D, 0xBB, 0x80 or body.size) + body
    }

    // EBML header (empty body) + Segment of unknown size + optional Void + SeekHead.
    private fun file(cuesPosition: Long, withVoid: Boolean = false): ByteArray {
        val seeks = seek(bytes(0x15, 0x49, 0xA9, 0x66), 0x1000) + seek(bytes(0x1C, 0x53, 0xBB, 0x6B), cuesPosition)
        val seekHead = bytes(0x11, 0x4D, 0x9B, 0x74, 0x80 or seeks.size) + seeks
        val void = if (withVoid) bytes(0xEC, 0x83, 0, 0, 0) else ByteArray(0)
        return bytes(0x1A, 0x45, 0xDF, 0xA3, 0x80) +
            bytes(0x18, 0x53, 0x80, 0x67, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) +
            void + seekHead + ByteArray(100)
    }

    // Segment data starts after the 5-byte EBML header and the 12-byte Segment header.
    private val segmentDataStart = 17L

    @Test
    fun findsTheCuesFromTheSeekHead() {
        assertEquals(segmentDataStart + 23_706_726_330L, ForkStreamIndex.cuesPosition(file(23_706_726_330L)))
    }

    @Test
    fun skipsAVoidBeforeTheSeekHead() {
        assertEquals(segmentDataStart + 5_000L, ForkStreamIndex.cuesPosition(file(5_000L, withVoid = true)))
    }

    @Test
    fun ignoresWhatIsNotMatroska() {
        assertNull(ForkStreamIndex.cuesPosition(ByteArray(0)))
        assertNull(ForkStreamIndex.cuesPosition(bytes(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70))) // MP4 ftyp
        assertNull(ForkStreamIndex.cuesPosition(file(5_000L).copyOf(30))) // cut before the SeekHead
    }

    // Real head of a 23.7 GB MP4 remux: ftyp (32 bytes) + mdat with a 64-bit size, moov at the end.
    private val mp4Head = bytes(
        0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6f, 0x6d, 0, 0, 2, 0,
        0x69, 0x73, 0x6f, 0x6d, 0x64, 0x62, 0x79, 0x31, 0x69, 0x73, 0x6f, 0x32, 0x6d, 0x70, 0x34, 0x31,
        0, 0, 0, 1, 0x6d, 0x64, 0x61, 0x74, 0, 0, 0, 0x05, 0x85, 0x07, 0xef, 0xab,
    ) + ByteArray(1000)

    @Test
    fun findsTheMp4MoovAfterTheMediaData() {
        assertEquals(23_706_726_347L, ForkStreamIndex.indexPosition(mp4Head))
        assertEquals(18_670_166, ForkLinkPrewarm.tailSize(mp4Head, 23_725_396_513L, ForkLinkPrewarm.MAX_TAIL_BYTES))
    }

    @Test
    fun fastStartMp4NeedsNoTail() {
        val moovFirst = bytes(0, 0, 0, 8, 0x66, 0x74, 0x79, 0x70, 0, 0, 0, 8, 0x6d, 0x6f, 0x6f, 0x76) + ByteArray(100)
        assertNull(ForkStreamIndex.indexPosition(moovFirst))
    }

    @Test
    fun tailGrowsOnlyUpToTheLimit() {
        val total = 23_725_396_513L
        val head = file(total - segmentDataStart - 18_670_166L)
        val max = ForkLinkPrewarm.MAX_TAIL_BYTES
        assertEquals(18_670_166, ForkLinkPrewarm.tailSize(head, total, max))
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSize(head, total, ForkLinkPrewarm.TAIL_BYTES))
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSize(file(1_000L), total, max)) // index at the start
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSize(null, total, max))
    }
}
