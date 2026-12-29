package io.github.axon07.channelbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalChannelTest {

    @Test
    fun parsesEveryProvider() {
        val ch = ExternalChannel.parse("external://tune/2?spectrum=2&yttv=BoRPzlkjwi4")!!
        assertEquals(2, ch.number)
        assertEquals(TuneMethod.SpectrumChannel(2), ch.methodFor(Provider.SPECTRUM))
        assertEquals(TuneMethod.YouTubeTv("BoRPzlkjwi4"), ch.methodFor(Provider.YOUTUBE_TV))
    }

    @Test
    fun parsesAppMethods() {
        val ch = ExternalChannel.parse("external://tune/233?spectrum=233&yttv=app:mlb")!!
        assertEquals(TuneMethod.App("mlb"), ch.methodFor(Provider.YOUTUBE_TV))
        assertEquals(TuneMethod.SpectrumChannel(233), ch.methodFor(Provider.SPECTRUM))
    }

    @Test
    fun singleProviderChannels() {
        val spectrumOnly = ExternalChannel.parse("external://tune/34?spectrum=34")!!
        assertNull(spectrumOnly.methodFor(Provider.YOUTUBE_TV))
        val yttvOnly = ExternalChannel.parse("external://tune/2001?yttv=bm_DB8-y0sU")!!
        assertEquals(TuneMethod.YouTubeTv("bm_DB8-y0sU"), yttvOnly.methodFor(Provider.YOUTUBE_TV))
        assertNull(yttvOnly.methodFor(Provider.SPECTRUM))
    }

    @Test
    fun dropsBadOrUnknownMethods() {
        val ch = ExternalChannel.parse("external://tune/9?spectrum=abc&yttv=bad code&dish=9")!!
        assertTrue(ch.methods.isEmpty())
        assertNull(ExternalChannel.parse("external://tune/x?yttv=a"))
        assertNull(ExternalChannel.parse("external://yttv/abc"))
        assertNull(ExternalChannel.parse("http://example.com/live.m3u8"))
        assertNull(ExternalChannel.parse(null))
    }

    @Test
    fun availability() {
        val both = "external://tune/2?spectrum=2&yttv=BoRPzlkjwi4"
        val spectrumOnly = "external://tune/34?spectrum=34"
        assertTrue(ExternalChannel.availableOn(both, Provider.YOUTUBE_TV))
        assertTrue(ExternalChannel.availableOn(spectrumOnly, Provider.SPECTRUM))
        assertFalse(ExternalChannel.availableOn(spectrumOnly, Provider.YOUTUBE_TV))
        assertTrue("streams play on any provider", ExternalChannel.availableOn("https://jmp2.uk/plu-1.m3u8", Provider.SPECTRUM))
        assertFalse("unknown external links are hidden", ExternalChannel.availableOn("external://none/23", Provider.SPECTRUM))
    }

    @Test
    fun launchSpecs() {
        assertEquals(
            LaunchSpec(listOf(KnownApps.YOUTUBE_TV), "https://tv.youtube.com/watch?v=BoRPzlkjwi4"),
            ExternalChannel.launchSpec(TuneMethod.YouTubeTv("BoRPzlkjwi4")),
        )
        assertEquals("com.spectrum.stva.androidtv", KnownApps.SPECTRUM)
        assertEquals(LaunchSpec(listOf(KnownApps.SPECTRUM)), ExternalChannel.launchSpec(TuneMethod.SpectrumChannel(35)))
        assertEquals(KnownApps.aliases["mlb"], ExternalChannel.launchSpec(TuneMethod.App("mlb")).packages)
        assertEquals(listOf("com.example.tv"), ExternalChannel.launchSpec(TuneMethod.App("com.example.tv")).packages)
        assertEquals("the MLB app", ExternalChannel.appName(TuneMethod.App("mlb")))
    }

    @Test
    fun providerSetting() {
        assertEquals(Provider.SPECTRUM, Provider.fromKey("spectrum"))
        assertEquals(Provider.DEFAULT, Provider.fromKey(null))
        assertEquals(Provider.DEFAULT, Provider.fromKey("cable"))
        assertEquals(Provider.SPECTRUM, Provider.YOUTUBE_TV.next())
        assertEquals(Provider.YOUTUBE_TV, Provider.SPECTRUM.next())
    }

    @Test
    fun generatedPlaylistParses() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-chno="2" tvg-id="cablebox.2" group-title="Local",FOX 2
            external://tune/2?spectrum=2&yttv=BoRPzlkjwi4
            #EXTINF:-1 tvg-chno="1000" tvg-id="5cb0cae7a461406ffe3f5213" group-title="Movies",Paramount Movie Channel
            https://jmp2.uk/plu-5cb0cae7a461406ffe3f5213.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(m3u.reader().buffered()).channels
        assertEquals(listOf(2, 1000), channels.map { it.number })
        assertEquals("external://tune/2?spectrum=2&yttv=BoRPzlkjwi4", channels[0].url)
        assertTrue(ExternalChannel.isExternal(channels[0].url))
        assertFalse(ExternalChannel.isExternal(channels[1].url))
    }

    @Test
    fun parsesVerifiedYttIdAndAppliesInlineRoutingRule() {
        // Dual-provider channel (35 ESPN): Spectrum default wins over YTT.
        val espn = ExternalChannel.parse("external://tune/35?spectrum=35&specweb=32645&ytt=Ss3IZh2dQ2Y&yttv=Ss3IZh2dQ2Y")!!
        assertEquals(32645L, espn.webTmsId)
        assertEquals("Ss3IZh2dQ2Y", espn.yttId)
        assertEquals(InlineTarget(InlineProvider.SPECTRUM, "32645"), espn.resolveInlineTarget(Provider.SPECTRUM))
        assertEquals(InlineTarget(InlineProvider.YTT, "Ss3IZh2dQ2Y"), espn.resolveInlineTarget(Provider.YOUTUBE_TV))

        // Spectrum-unentitled, YTT-verified (696 Hallmark Family, 147 GFAM): rescued by YTT.
        val hallmarkFamily = ExternalChannel.parse("external://tune/696?spectrum=696&ytt=kEpUfHpFdc4&yttv=kEpUfHpFdc4")!!
        assertNull(hallmarkFamily.webTmsId)
        assertEquals("kEpUfHpFdc4", hallmarkFamily.yttId)
        assertEquals(InlineTarget(InlineProvider.YTT, "kEpUfHpFdc4"), hallmarkFamily.resolveInlineTarget(Provider.SPECTRUM))

        val gfam = ExternalChannel.parse("external://tune/147?spectrum=147&ytt=TCa_PaxJhDs&yttv=TCa_PaxJhDs")!!
        assertEquals(InlineTarget(InlineProvider.YTT, "TCa_PaxJhDs"), gfam.resolveInlineTarget(Provider.SPECTRUM))

        // Unverified YTT (73 SYFY has yttv= but no ytt=): stays unavailable inline until verified.
        val syfy = ExternalChannel.parse("external://tune/73?spectrum=73&yttv=HYOkr2hzVz0")!!
        assertNull(syfy.yttId)
        assertNull(syfy.resolveInlineTarget(Provider.SPECTRUM))

        // Science 83: Spectrum-only, not entitled online, not on YTT.
        val science = ExternalChannel.parse("external://tune/83?spectrum=83")!!
        assertNull(science.resolveInlineTarget(Provider.SPECTRUM))

        // Malformed ytt= rejected.
        val badYtt = ExternalChannel.parse("external://tune/99?spectrum=99&ytt=bad/id")!!
        assertNull(badYtt.yttId)
    }

    @Test
    fun availabilityInInlineModeIncludesVerifiedYttOnlyChannels() {
        val yttOnly = "external://tune/2001?ytt=bm_DB8-y0sU&yttv=bm_DB8-y0sU"
        assertFalse(ExternalChannel.availableOn(yttOnly, Provider.SPECTRUM, inlineEnabled = false))
        assertTrue(ExternalChannel.availableOn(yttOnly, Provider.SPECTRUM, inlineEnabled = true))
        assertTrue(ExternalChannel.availableOn(yttOnly, Provider.YOUTUBE_TV, inlineEnabled = false))

        // NewsNation 23 gained verified ytt= even without yttv=.
        val newsNation = "external://tune/23?spectrum=23&specweb=91096&ytt=ZIzM3eNrylg"
        assertTrue(ExternalChannel.availableOn(newsNation, Provider.YOUTUBE_TV, inlineEnabled = false))
        assertEquals(
            InlineTarget(InlineProvider.SPECTRUM, "91096"),
            ExternalChannel.parse(newsNation)!!.resolveInlineTarget(Provider.SPECTRUM),
        )
    }
}
