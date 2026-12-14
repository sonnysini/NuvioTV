package com.nuvio.tv.core.streams

import com.nuvio.tv.domain.model.StreamBadge

/**
 * Fork: badges are matched field by field (filename, name, description, parsed quality...). A pack
 * rule like "SDR = WEB-DL/HEVC/BluRay without HDR" then fires on a lone "WEB-DL" field of an HDR
 * file. A stream cannot be SDR and HDR/Dolby Vision at once: the HDR side wins.
 */
internal object ForkBadgeConsistency {
    private val SDR_NAME = Regex("""^\s*sdr\s*$""", RegexOption.IGNORE_CASE)
    private val HDR_NAME = Regex("""hdr|\bdv\b|\bdovi\b|dolby[\s._-]?vision""", RegexOption.IGNORE_CASE)

    fun dropContradictions(badges: List<StreamBadge>): List<StreamBadge> {
        if (badges.size < 2) return badges
        if (badges.none { SDR_NAME.matches(it.name) }) return badges
        if (badges.none { HDR_NAME.containsMatchIn(it.name) }) return badges
        return badges.filterNot { SDR_NAME.matches(it.name) }
    }
}
