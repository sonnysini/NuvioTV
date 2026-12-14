package com.nuvio.tv.core.streams

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fork: SDR next to HDR. Patterns = the minimalist pack on Sonny's TV. */
class ForkBadgeConsistencyTest {
    private val filters = StreamBadgeMatcher.compile(
        StreamBadgeRules(
            imports = listOf(
                StreamBadgeImport(
                    sourceUrl = "https://example.com/minimalist.json",
                    isActive = true,
                    filters = listOf(
            StreamBadgeFilter(groupId = "gr", name = "4K", pattern = "(?i)^(?=.*(?:2160[pi]?|4k|uhd))(?!.*(?:1080[pi]?|720[pi]?))", imageURL = "https://cdn/4K.svg"),
            StreamBadgeFilter(groupId = "gr", name = "1080p", pattern = "(?i)\\b1080[pi]?\\b", imageURL = "https://cdn/1080p.svg"),
            StreamBadgeFilter(groupId = "gq", name = "Remux", pattern = "(?i)\\b(?:bd|uhd)?remux\\b", imageURL = "https://cdn/Remux.svg"),
            StreamBadgeFilter(groupId = "gq", name = "BluRay", pattern = "(?i)^(?=.*(?:bluray|blu-ray|\\bb[dr][-_. ]?rip\\b|\\bbd(?:25|50|r|mv)?\\b))(?!.*\\b(?:bd|uhd)?remux\\b)", imageURL = "https://cdn/BluRay.svg"),
            StreamBadgeFilter(groupId = "gq", name = "WebDL", pattern = "(?i)\\b(?:web[-_. ]?dl|webdl|web(?![-_. ]?rip)\\b)", imageURL = "https://cdn/WebDL.svg"),
            StreamBadgeFilter(groupId = "gv", name = "DV", pattern = "(?i)(?:\\b(?:dv|dovi|dolby[\\s._-]?vision)\\b|\u2063)", imageURL = "https://cdn/DV.svg"),
            StreamBadgeFilter(groupId = "gv", name = "HDR10+", pattern = "(?i)(?:^(?!.*\\b(?:dv|dovi|dolby[\\s._-]?vision)\\b)(?!.*\u2063)(?=.*hdr[\\s._-]?10[\\s._-]?(?:\\+|plus|p))|\u2064)", imageURL = "https://cdn/HDR10+.svg"),
            StreamBadgeFilter(groupId = "gv", name = "HDR", pattern = "(?i)^(?!.*\\b(?:dv|dovi|dolby[\\s._-]?vision)\\b)(?!.*[\u2063\u2064])(?!.*hdr[\\s._-]?10[\\s._-]?(?:\\+|plus|p))(?:(?=.*\\bhdr(?!ip))|(?=.*\u2061)|(?=.*(?:(?:2160p?|\\buhd\\b|\\b4k\\b)[\\s\\S]*(?:bd|uhd)?remux|(?:bd|uhd)?remux[\\s\\S]*(?:2160p?|\\buhd\\b|\\b4k\\b)))(?!.*\\bsdr\\b)(?!.*\u2062))", imageURL = "https://cdn/HDR.svg"),
            StreamBadgeFilter(groupId = "gv", name = "SDR", pattern = "(?i)^(?!.*[\u2063\u2064\u2061])(?!.*\\bhdr(?!ip))(?!.*\\b(?:dv|dovi|dolby[\\s._-]?vision)\\b)(?:(?=.*(?:\\bsdr\\b|\\bhdtv\\b|web[-_. ]?rip|webrip|hd[-_. ]?rip|\\brip\\b|\\bdvdrip\\b|\\bb[dr][-_. ]?rip\\b|\\bblu[-_. ]?ray(?:rip)?\\b|\\bbd(?:25|50|r|mv)?\\b|\\b(?:bd|uhd)?remux\\b|\\bxvid\\b|\\bdivx\\b|\\bh264\\b|\\bavc\\b|\\bx265\\b|\\bhevc\\b|web[-_. ]?dl|webdl|web(?![-_. ]?rip)\\b))(?:(?!.*(?:(?:2160p?|\\buhd\\b|\\b4k\\b)[\\s\\S]*(?:bd|uhd)?remux|(?:bd|uhd)?remux[\\s\\S]*(?:2160p?|\\buhd\\b|\\b4k\\b)))|(?=.*\\bsdr\\b))|(?=.*\u2062))", imageURL = "https://cdn/SDR.svg"),
            StreamBadgeFilter(groupId = "gv", name = "10bit", pattern = "(?i)\\b10[\\s._-]?bit\\b", imageURL = "https://cdn/10bit.svg"),
            StreamBadgeFilter(groupId = "gco", name = "HEVC", pattern = "(?i)\\b(?:hevc|h[\\s._-]?265|x265)\\b", imageURL = "https://cdn/HEVC.svg"),
            StreamBadgeFilter(groupId = "gco", name = "H.264", pattern = "(?i)\\b(?:avc|h[\\s._-]?264|x264)\\b", imageURL = "https://cdn/H.264.svg"),
            StreamBadgeFilter(groupId = "ga", name = "TrueHD", pattern = "(?i)(?:\\btrue[ ._-]?hd\\b|^(?=.*\\batmos\\b)(?=.*\\bremux\\b)(?!.*\\b(?:true[ ._-]?hd|ddp|dd\\+|e-?ac3|eac3)\\b).+\$)", imageURL = "https://cdn/TrueHD.svg"),
            StreamBadgeFilter(groupId = "ga", name = "Atmos", pattern = "(?i)^(?!.*\\btrue[ _\\.\\-]?hd\\b).*\\batmos\\b.*\$", imageURL = "https://cdn/Atmos.svg"),
            StreamBadgeFilter(groupId = "ga", name = "DTS-HD MA", pattern = "(?i)^(?=.*\\bdts[-_. ]?(?:hd[-_. ]?)?ma\\b)(?!.*\\bdts[-_.: ]?x\\b)", imageURL = "https://cdn/DTS-HDMA.svg"),
            StreamBadgeFilter(groupId = "ga", name = "DTS", pattern = "(?i)^(?=.*\\bDTS\\b)(?!.*\\bdts[-_. ]?(?:hd|ma|xll|x)\\b)", imageURL = "https://cdn/DTS.svg"),
            StreamBadgeFilter(groupId = "ga", name = "DD+", pattern = "(?i)^(?=.*(?:\\bddp|\\bdd\\+|\\beac-?3|\\be-?ac-?3))(?!.*\\batmos\\b)(?!.*\\btrue[\\s._-]?hd\\b)(?!.*\\b(?:dv|dovi|dolby[\\s._-]?vision)\\b)", imageURL = "https://cdn/DD+.svg"),
            StreamBadgeFilter(groupId = "ga", name = "DD", pattern = "(?i)^(?=.*\\b(?:dd[25][. ][01]|dd[^p+a-z]\\b|\\bac-?3)\\b)(?!.*(?:\\bddp|\\bdd\\+|\\beac-?3|\\be-?ac-?3))(?!.*\\btrue[\\s._-]?hd\\b)(?!.*\\batmos\\b)(?!.*\\b(?:dv|dovi|dolby[\\s._-]?vision)\\b)", imageURL = "https://cdn/DD.svg"),
            StreamBadgeFilter(groupId = "gc", name = "7.1", pattern = "[^0-9][7-8][. ][01](?![0-9])", imageURL = "https://cdn/7.1.svg"),
            StreamBadgeFilter(groupId = "gc", name = "5.1", pattern = "^(?=.*[^0-9]5[. ][01](?![0-9]))(?!.*[^0-9][7-8][. ][01](?![0-9]))", imageURL = "https://cdn/5.1.svg")
                    )
                )
            )
        )
    )

    // [title] stands for a lone field such as the parsed quality "WEB-DL".
    private fun stream(name: String, description: String?, filename: String?, title: String? = null) = Stream(
        name = name,
        title = title,
        description = description,
        url = "https://example.com/file.mkv",
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = StreamBehaviorHints(
            notWebReady = null,
            bingeGroup = null,
            countryWhitelist = null,
            proxyHeaders = null,
            filename = filename
        ),
        addonName = "AIO Casa",
        addonLogo = null
    )

    private val spiderMan = stream(
        name = "AIO Casa 4K",
        description = "Spider-Man IMAX WEB-DL HDR",
        filename = "Spider-Man.Brand.New.Day.2026.IMAX.2160p.WEB-DL.DDP5.1.Atmos.HDR.H.265-BND.mkv",
        title = "WEB-DL"
    )

    private fun names(stream: Stream) = StreamBadgeMatcher.matchedBadges(stream, filters).map { it.name }

    @Test
    fun hdrFileWithALoneWebDlFieldIsNotSdr() {
        val badges = names(spiderMan)
        assertTrue(badges.toString(), "HDR" in badges)
        assertFalse(badges.toString(), "SDR" in badges)
    }

    @Test
    fun pooledMatchingDropsSdrToo() {
        val badges = StreamBadgeMatcher.matchedBadgesPooled(spiderMan, filters, HashMap()).map { it.name }
        assertTrue("HDR" in badges)
        assertFalse("SDR" in badges)
    }

    @Test
    fun plainSdrFileKeepsSdr() {
        val badges = names(stream("AIO Casa", null, "Movie.2019.1080p.BluRay.x264-GRP.mkv"))
        assertTrue(badges.toString(), "SDR" in badges)
    }
}
