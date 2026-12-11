package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkDeviceVideoCapsTest {

    @After
    fun reset() {
        ForkDeviceVideoCaps.canDecodeUhdOverride = null
    }

    @Test
    fun `4K tags are recognised in name, title and filename`() {
        assertTrue(ForkDeviceVideoCaps.isUhd(stream(name = "AIO Casa\n4K")))
        assertTrue(ForkDeviceVideoCaps.isUhd(stream(name = "TB 2160p")))
        assertTrue(ForkDeviceVideoCaps.isUhd(stream(filename = "Home.Alone.1990.2160p.UHD.BluRay.mkv")))
        assertTrue(ForkDeviceVideoCaps.isUhd(stream(name = "[UHD] Remux")))
        assertFalse(ForkDeviceVideoCaps.isUhd(stream(name = "AIO Casa 1080p", filename = "Home.Alone.1990.1080p.mkv")))
        // Look-alikes inside other words or numbers are not 4K.
        assertFalse(ForkDeviceVideoCaps.isUhd(stream(name = "x264 14K views", filename = "Show.S01E04K.mkv")))
        assertFalse(ForkDeviceVideoCaps.isUhd(stream(filename = "Movie.21600.mkv")))
    }

    @Test
    fun `devices limited to 1080p skip 4K sources in autoplay`() {
        ForkDeviceVideoCaps.canDecodeUhdOverride = false
        val uhd = stream(name = "AIO 4K", url = "https://x/uhd.mkv")
        val fhd = stream(name = "AIO 1080p", url = "https://x/fhd.mkv")
        assertEquals(fhd, select(listOf(uhd, fhd)))
    }

    @Test
    fun `4K capable devices keep the usual pick`() {
        ForkDeviceVideoCaps.canDecodeUhdOverride = true
        val uhd = stream(name = "AIO 4K", url = "https://x/uhd.mkv")
        val fhd = stream(name = "AIO 1080p", url = "https://x/fhd.mkv")
        assertEquals(uhd, select(listOf(uhd, fhd)))
    }

    @Test
    fun `a kept 4K last link is not reused on a 1080p device`() {
        ForkDeviceVideoCaps.canDecodeUhdOverride = false
        assertTrue(ForkDeviceVideoCaps.isUndecodableUhd("AIO Casa 4K", null, "Remux HDR"))
        assertFalse(ForkDeviceVideoCaps.isUndecodableUhd("AIO Casa 1080p", "Home.Alone.1080p.mkv", null))
        ForkDeviceVideoCaps.canDecodeUhdOverride = true
        assertFalse(ForkDeviceVideoCaps.isUndecodableUhd("AIO Casa 4K", null, null))
    }

    @Test
    fun `when only 4K exists the list is left untouched`() {
        ForkDeviceVideoCaps.canDecodeUhdOverride = false
        val uhd = stream(name = "AIO 4K", url = "https://x/uhd.mkv")
        assertEquals(uhd, select(listOf(uhd)))
    }

    private fun select(streams: List<Stream>): Stream? = StreamAutoPlaySelector.selectAutoPlayStream(
        streams = streams,
        mode = StreamAutoPlayMode.FIRST_STREAM,
        regexPattern = "",
        source = StreamAutoPlaySource.ALL_SOURCES,
        installedAddonNames = setOf("AIO"),
        selectedAddons = emptySet(),
        selectedPlugins = emptySet()
    )

    private fun stream(name: String? = null, url: String? = null, filename: String? = null): Stream = Stream(
        name = name,
        title = null,
        description = null,
        url = url,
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
        addonName = "AIO",
        addonLogo = null
    )
}
