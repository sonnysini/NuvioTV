package com.nuvio.tv.ui.screens.player

/**
 * Fork: finds where the index of a stream starts, from the first bytes of the file: the Matroska
 * Cues, or the MP4 moov written after the media data.
 *
 * Big remuxes keep an index of 10-20 MB at the end of the file. The player reads it before the
 * first frame, so the prewarm keeps exactly that range in memory instead of a fixed 6 MB tail.
 * Pure Kotlin so it can be unit tested.
 */
internal object ForkStreamIndex {
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_CUES = 0x1C53BB6BL

    /** Absolute file position of the index, or null when [head] does not tell it. */
    fun indexPosition(head: ByteArray): Long? = cuesPosition(head) ?: moovPosition(head)

    /**
     * MP4: walks the top-level boxes. When the box that starts past [head] follows the media data
     * (mdat), that is where the moov is. A moov inside [head] (fast start) needs no tail: null.
     */
    fun moovPosition(head: ByteArray): Long? {
        if (head.size < 8 || String(head, 4, 4, Charsets.ISO_8859_1) != "ftyp") return null
        var pos = 0L
        var lastType = ""
        while (pos + 8 <= head.size) {
            val p = pos.toInt()
            val type = String(head, p + 4, 4, Charsets.ISO_8859_1)
            if (type == "moov") return null
            var size = readUInt(head, p, 4)
            if (size == 1L) {
                if (p + 16 > head.size) return null
                size = readUInt(head, p + 8, 8)
            }
            if (size < 8) return null // 0 = box runs to the end of the file
            lastType = type
            pos += size
        }
        return pos.takeIf { lastType == "mdat" }
    }

    /** Absolute file position of the Matroska Cues element, or null when [head] does not tell it. */
    fun cuesPosition(head: ByteArray): Long? {
        var pos = 0
        val ebml = readElement(head, pos) ?: return null
        if (ebml.id != ID_EBML || ebml.size == null) return null
        pos = ebml.dataStart + ebml.size.toInt()
        val segment = readElement(head, pos) ?: return null
        if (segment.id != ID_SEGMENT) return null
        val segmentDataStart = segment.dataStart.toLong()
        // The SeekHead is normally the first child of the Segment (sometimes after a Void).
        pos = segment.dataStart
        repeat(4) {
            val child = readElement(head, pos) ?: return null
            val size = child.size ?: return null
            if (child.id == ID_SEEK_HEAD) {
                val end = minOf(head.size.toLong(), child.dataStart + size).toInt()
                return seekHeadCues(head, child.dataStart, end)?.let { segmentDataStart + it }
            }
            pos = (child.dataStart + size).takeIf { it < head.size }?.toInt() ?: return null
        }
        return null
    }

    private fun seekHeadCues(head: ByteArray, start: Int, end: Int): Long? {
        var pos = start
        while (pos < end) {
            val seek = readElement(head, pos) ?: return null
            val size = seek.size?.toInt() ?: return null
            if (seek.id == ID_SEEK) {
                var id: Long? = null
                var position: Long? = null
                var p = seek.dataStart
                val seekEnd = minOf(end, seek.dataStart + size)
                while (p < seekEnd) {
                    val field = readElement(head, p) ?: break
                    val fieldSize = field.size?.toInt() ?: break
                    if (field.dataStart + fieldSize > head.size) break
                    val value = readUInt(head, field.dataStart, fieldSize)
                    when (field.id) {
                        ID_SEEK_ID -> id = value
                        ID_SEEK_POSITION -> position = value
                    }
                    p = field.dataStart + fieldSize
                }
                if (id == ID_CUES && position != null) return position
            }
            pos = seek.dataStart + size
        }
        return null
    }

    private class Element(val id: Long, val size: Long?, val dataStart: Int)

    /** EBML element header at [pos]; size null = unknown size. */
    private fun readElement(buf: ByteArray, pos: Int): Element? {
        val id = readVint(buf, pos, keepMarker = true) ?: return null
        val size = readVint(buf, pos + id.second, keepMarker = false) ?: return null
        val allOnes = (1L shl (7 * size.second)) - 1
        return Element(id.first, size.first.takeIf { it != allOnes }, pos + id.second + size.second)
    }

    /** (value, length) of the variable-length integer at [pos]. */
    private fun readVint(buf: ByteArray, pos: Int, keepMarker: Boolean): Pair<Long, Int>? {
        if (pos >= buf.size) return null
        val first = buf[pos].toInt() and 0xFF
        if (first == 0) return null
        val length = Integer.numberOfLeadingZeros(first) - 23
        if (length > 8 || pos + length > buf.size) return null
        var value = if (keepMarker) first.toLong() else (first and (0xFF shr length)).toLong()
        for (i in 1 until length) value = (value shl 8) or (buf[pos + i].toLong() and 0xFF)
        return value to length
    }

    private fun readUInt(buf: ByteArray, pos: Int, size: Int): Long {
        var value = 0L
        for (i in 0 until minOf(size, 8)) value = (value shl 8) or (buf[pos + i].toLong() and 0xFF)
        return value
    }
}
