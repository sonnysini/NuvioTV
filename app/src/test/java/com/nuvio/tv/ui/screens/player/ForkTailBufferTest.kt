package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ForkTailBufferTest {

    private val total = 1_000L
    private val bytes = ByteArray(100) { it.toByte() } // file positions 900..999
    private val tail = TailBuffer(total, bytes)

    @Test
    fun coversOnlyReadsInsideTheTail() {
        assertEquals(900L, tail.start)
        assertTrue(tail.covers(900, -1))
        assertTrue(tail.covers(950, 50))
        assertTrue(tail.covers(999, 1))
        assertFalse(tail.covers(899, -1))
        assertFalse(tail.covers(899, 10))
        assertFalse(tail.covers(950, 51))
        assertFalse(tail.covers(1_000, -1))
    }

    @Test
    fun copiesTheBytesAtTheirFilePosition() {
        val target = ByteArray(10)
        assertEquals(10, tail.copy(950, target, 0, 10))
        assertArrayEquals(ByteArray(10) { (50 + it).toByte() }, target)
    }

    @Test
    fun stopsAtTheEndOfTheStream() {
        val target = ByteArray(10)
        assertEquals(5, tail.copy(995, target, 2, 10))
        assertEquals(95.toByte(), target[2])
        assertEquals(99.toByte(), target[6])
        assertEquals(-1, tail.copy(1_000, target, 0, 10))
    }

    @Test
    fun copiesIntoByteBuffers() {
        val target = ByteBuffer.allocate(4)
        assertEquals(4, tail.copy(900, target, 10))
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), target.array())
    }

    @Test
    fun readsTheTotalFromContentRange() {
        assertEquals(65_970_331_942L, ForkLinkPrewarm.totalFromContentRange("bytes 0-0/65970331942"))
        assertEquals(null, ForkLinkPrewarm.totalFromContentRange("bytes 0-0/*"))
        assertEquals(null, ForkLinkPrewarm.totalFromContentRange(null))
    }

    @Test
    fun headServesTheStartOfTheFileOnly() {
        val head = HeadBuffer(total, ByteArray(100) { it.toByte() }) // file positions 0..99
        assertEquals(0L, head.start)
        assertEquals(100L, head.end)
        assertEquals(5, head.copy(95, ByteArray(10), 0, 10))
        assertEquals(-1, head.copy(100, ByteArray(10), 0, 10))
        val buffer = ByteBuffer.allocate(4)
        assertEquals(4, head.copy(0, buffer, 10))
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), buffer.array())
    }

    @Test
    fun headCoversTheBiggestHeaderSeen() {
        // The Dark Knight remux: the player read 822 780 bytes of header before the index.
        assertTrue(ForkLinkPrewarm.HEAD_KEEP_BYTES >= 822_780)
        assertEquals(1024 * 1024, ForkLinkPrewarm.HEAD_KEEP_BYTES)
    }

    @Test
    fun detailPageTailFitsAnMp4MoovOf25Mb() {
        val mb = 1024 * 1024
        assertTrue(ForkLinkPrewarm.MAX_TAIL_BYTES >= 25 * mb)
        assertEquals(32 * mb, ForkLinkPrewarm.MAX_TAIL_BYTES)
    }

    @Test
    fun tailIsExactlyTheIndexWhenTheHeaderTellsWhereItStarts() {
        val mb = 1024L * 1024
        val total = 83_100_000_000L
        // Small Matroska indexes (Spider-Man remux 2.7 MB, an episode 40 KB): just them, no 6 MB floor.
        assertEquals(2_831_155, ForkLinkPrewarm.tailSizeAt(total - 2_831_155, total, ForkLinkPrewarm.MAX_TAIL_BYTES))
        assertEquals(41_943, ForkLinkPrewarm.tailSizeAt(total - 41_943, total, ForkLinkPrewarm.TAIL_BYTES))
        // Exactly the ceiling still fits; one byte more keeps the blind tail.
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSizeAt(total - 6 * mb, total, ForkLinkPrewarm.TAIL_BYTES))
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSizeAt(total - 6 * mb - 1, total, ForkLinkPrewarm.TAIL_BYTES))
        // Unknown index, or a position past the end: the blind tail as before.
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSizeAt(null, total, ForkLinkPrewarm.MAX_TAIL_BYTES))
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSizeAt(total, total, ForkLinkPrewarm.MAX_TAIL_BYTES))
        assertEquals(ForkLinkPrewarm.TAIL_BYTES, ForkLinkPrewarm.tailSizeAt(total + 10, total, ForkLinkPrewarm.MAX_TAIL_BYTES))
    }

    @Test
    fun aFullLinkListDropsOnlyItsOldestLinks() {
        val links = HashMap<String, Long>()
        (1..5).forEach { links["u$it"] = it * 10L }
        links.forkDropOldest(5) { it }
        assertEquals(setOf("u2", "u3", "u4", "u5"), links.keys)
        links["u6"] = 60L
        links.forkDropOldest(3) { it }
        assertEquals(setOf("u5", "u6"), links.keys)
    }

    @Test
    fun onlyAMissingServerIsUnreachable() {
        assertTrue(ForkLinkPrewarm.isUnreachable(java.net.ConnectException("Failed to connect to /192.168.1.101:7171")))
        assertTrue(ForkLinkPrewarm.isUnreachable(java.net.NoRouteToHostException()))
        assertTrue(ForkLinkPrewarm.isUnreachable(java.net.UnknownHostException("gone.example")))
        assertFalse(ForkLinkPrewarm.isUnreachable(java.net.SocketTimeoutException()))
        assertFalse(ForkLinkPrewarm.isUnreachable(java.io.IOException("unexpected end of stream")))
    }
}
