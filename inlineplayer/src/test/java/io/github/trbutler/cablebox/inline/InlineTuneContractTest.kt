package io.github.trbutler.cablebox.inline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InlineTuneContractTest {

    @Test
    fun tuneKeySeparatesProviderNamespaces() {
        val spec = InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_SPECTRUM, "12345")
        val ytt = InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_YTT, "12345")
        assertNotEquals("same ref in different providers must not collide", spec, ytt)
        assertEquals("https://watch.spectrum.net/livetv?tmsid=12345", spec.watchUrl())
        assertEquals("https://tv.youtube.com/watch/12345", ytt.watchUrl())
        assertEquals(12345L, spec.tmsidOrZero())
        assertEquals(0L, ytt.tmsidOrZero())
    }

    @Test
    fun watchUrlRejectsInvalidRefs() {
        assertNull(InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_SPECTRUM, "abc").watchUrl())
        assertNull(InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_SPECTRUM, "0").watchUrl())
        assertNull(InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_YTT, "bad/path").watchUrl())
        assertNull(InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_YTT, "bad?x=1").watchUrl())
        assertNull(InlineTuneContract.TuneKey("unknown", "12345").watchUrl())
    }

    @Test
    fun parseTargetHandlesProviderAwareAndLegacyIntents() {
        assertEquals(
            InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_SPECTRUM, "32645"),
            InlineTuneContract.parseTarget("spectrum", "32645", null, 0L),
        )
        assertEquals(
            InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_YTT, "kEpUfHpFdc4"),
            InlineTuneContract.parseTarget("ytt", "kEpUfHpFdc4", null, 0L),
        )
        assertEquals(
            InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_YTT, "TCa_PaxJhDs"),
            InlineTuneContract.parseTarget("ytt", null, "TCa_PaxJhDs", 0L),
        )
        assertEquals(
            InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_YTT, "VlWoYVR-sj0"),
            InlineTuneContract.parseTarget(null, null, "VlWoYVR-sj0", 0L),
        )
        assertEquals(
            InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_SPECTRUM, "66268"),
            InlineTuneContract.parseTarget(null, null, null, 66268L),
        )
        assertNull(InlineTuneContract.parseTarget("unknown", "12345", null, 66268L))
        assertNull(InlineTuneContract.parseTarget("ytt", "bad/id", null, 0L))
    }

    @Test
    fun surfListCrossesProviderBoundariesAndKeysByProviderAndRef() {
        val entries = InlineTuneContract.buildSurfEntries(
            numbers = intArrayOf(35, 147, 696, 999),
            providers = arrayOf("spectrum", "ytt", "ytt", "spectrum"),
            providerRefs = arrayOf("32645", "TCa_PaxJhDs", "kEpUfHpFdc4", "TCa_PaxJhDs"),
            legacyTmsids = null,
            names = arrayOf("ESPN", "GFAM", "Hallmark Family", "Bad Spectrum"),
        )
        // Entry 999 has non-numeric Spectrum ref and is filtered out.
        assertEquals(3, entries.size)
        assertEquals(0, InlineTuneContract.findSurfIndex(entries, InlineTuneContract.TuneKey("spectrum", "32645")))
        assertEquals(1, InlineTuneContract.findSurfIndex(entries, InlineTuneContract.TuneKey("ytt", "TCa_PaxJhDs")))
        assertEquals(-1, InlineTuneContract.findSurfIndex(entries, InlineTuneContract.TuneKey("spectrum", "TCa_PaxJhDs")))
        assertEquals(2, InlineTuneContract.findSurfByNumber(entries, 696))
        assertEquals(0, InlineTuneContract.stepIndex(2, 1, entries.size))
        assertEquals(2, InlineTuneContract.stepIndex(0, -1, entries.size))
    }

    @Test
    fun surfListSupportsLegacyTmsidsFallback() {
        val entries = InlineTuneContract.buildSurfEntries(
            numbers = intArrayOf(26, 35),
            providers = null,
            providerRefs = null,
            legacyTmsids = longArrayOf(66268L, 32645L),
            names = arrayOf("Hallmark", "ESPN"),
        )
        assertEquals(2, entries.size)
        assertEquals(InlineTuneContract.TuneKey("spectrum", "66268"), entries[0].key)
        assertEquals(InlineTuneContract.TuneKey("spectrum", "32645"), entries[1].key)
    }
}
