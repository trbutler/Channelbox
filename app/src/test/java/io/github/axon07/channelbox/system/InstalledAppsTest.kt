package io.github.axon07.channelbox.system

import org.junit.Assert.assertEquals
import org.junit.Test

class InstalledAppsTest {

    private fun entry(label: String, pkg: String) = TvAppEntry(label, pkg, null)

    @Test
    fun hidesOurselves() {
        val all = listOf(entry("Cablebox", "io.github.trbutler.cablebox"), entry("YouTube TV", "com.google.android.youtube.tvunplugged"))
        assertEquals(
            listOf(entry("YouTube TV", "com.google.android.youtube.tvunplugged")),
            InstalledApps.visibleEntries(all, "io.github.trbutler.cablebox"),
        )
    }

    @Test
    fun sortsByNameIgnoringCase() {
        val all = listOf(
            entry("Spectrum TV", "com.spectrum.stva.androidtv"),
            entry("MLB", "com.bamnetworks.mobile.android.gameday.atbat"),
            entry("YouTube TV", "com.google.android.youtube.tvunplugged"),
        )
        assertEquals(
            listOf("MLB", "Spectrum TV", "YouTube TV"),
            InstalledApps.visibleEntries(all, "io.github.trbutler.cablebox").map { it.label },
        )
    }

    @Test
    fun emptyStaysEmpty() {
        assertEquals(emptyList<TvAppEntry>(), InstalledApps.visibleEntries(emptyList(), "io.github.trbutler.cablebox"))
    }
}
