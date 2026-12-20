package io.github.axon07.channelbox.data

import android.view.KeyEvent
import io.github.axon07.channelbox.data.RemoteRouter.Decision
import io.github.axon07.channelbox.data.RemoteRouter.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteRouterTest {

    private val me = "io.github.trbutler.cablebox"
    private fun decide(key: Key, fg: String?, provider: Provider = Provider.YOUTUBE_TV) =
        RemoteRouter.decide(key, fg, me, provider)

    @Test
    fun mapsKeys() {
        assertEquals(Key.CHANNEL_UP, RemoteRouter.key(KeyEvent.KEYCODE_CHANNEL_UP))
        assertEquals(Key.CHANNEL_DOWN, RemoteRouter.key(KeyEvent.KEYCODE_PAGE_DOWN))
        assertEquals(Key.LAST, RemoteRouter.key(KeyEvent.KEYCODE_LAST_CHANNEL))
        assertEquals(Key.GUIDE, RemoteRouter.key(KeyEvent.KEYCODE_GUIDE))
        assertEquals(Key.DIGIT, RemoteRouter.key(KeyEvent.KEYCODE_7))
        assertEquals(Key.DIGIT, RemoteRouter.key(KeyEvent.KEYCODE_NUMPAD_3))
        assertEquals(Key.OTHER, RemoteRouter.key(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(7, RemoteRouter.digit(KeyEvent.KEYCODE_7))
        assertEquals(3, RemoteRouter.digit(KeyEvent.KEYCODE_NUMPAD_3))
    }

    @Test
    fun ownAppHandlesItsOwnKeys() {
        Key.entries.filter { it != Key.GUIDE }.forEach { assertEquals(Decision.PASS, decide(it, me)) }
        assertEquals(Decision.PASS, decide(Key.GUIDE, null))
    }

    @Test
    fun guideIsReclaimedEverywhere() {
        assertEquals(Decision.CONSUME, decide(Key.GUIDE, "com.google.android.apps.tv.launcherx"))
        assertEquals(Decision.CONSUME, decide(Key.GUIDE, me))
        assertEquals(Decision.CONSUME, decide(Key.GUIDE, KnownApps.YOUTUBE_TV))
        assertEquals(Decision.CONSUME, decide(Key.GUIDE, KnownApps.SPECTRUM, Provider.SPECTRUM))
    }

    @Test
    fun otherAppsAreLeftAlone() {
        listOf(Key.CHANNEL_UP, Key.DIGIT, Key.LAST, Key.INFO).forEach {
            assertEquals(Decision.PASS, decide(it, "com.netflix.ninja"))
        }
    }

    @Test
    fun youTubeTvKeysBelongToTheLineup() {
        listOf(Key.CHANNEL_UP, Key.CHANNEL_DOWN, Key.DIGIT, Key.LAST).forEach {
            assertEquals(Decision.CONSUME, decide(it, KnownApps.YOUTUBE_TV))
        }
        assertEquals(Decision.PASS, decide(Key.INFO, KnownApps.YOUTUBE_TV))
        assertEquals(Decision.CONSUME, decide(Key.CHANNEL_UP, KnownApps.aliases.getValue("mlb").first()))
    }

    @Test
    fun spectrumTunesItsOwnNumbers() {
        assertEquals(Decision.OBSERVE, decide(Key.DIGIT, KnownApps.SPECTRUM, Provider.SPECTRUM))
        assertEquals(Decision.OBSERVE, decide(Key.CHANNEL_UP, KnownApps.SPECTRUM, Provider.SPECTRUM))
        assertEquals(Decision.CONSUME, decide(Key.LAST, KnownApps.SPECTRUM, Provider.SPECTRUM))
        // Spectrum open while YouTube TV is the provider: our lineup wins.
        assertEquals(Decision.CONSUME, decide(Key.DIGIT, KnownApps.SPECTRUM, Provider.YOUTUBE_TV))
    }

    @Test
    fun overlayOpensOverBothProviders() {
        assertEquals(Key.OVERLAY, RemoteRouter.key(KeyEvent.KEYCODE_STAR))
        listOf(KnownApps.YOUTUBE_TV, KnownApps.SPECTRUM).forEach {
            assertEquals(Decision.CONSUME, decide(Key.OVERLAY, it))
        }
        assertEquals(Decision.CONSUME, decide(Key.OVERLAY, KnownApps.SPECTRUM, Provider.SPECTRUM))
    }

    @Test
    fun overlayDrivesOnlyItsOwnKeys() {
        listOf(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_STAR,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_LAST_CHANNEL, KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_3,
        ).forEach { assertTrue("overlay drives $it", RemoteRouter.overlayHandles(it)) }
        // Volume, power, home and menu pass through, even with the overlay open.
        listOf(
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_MENU,
        ).forEach { assertFalse("overlay leaves $it alone", RemoteRouter.overlayHandles(it)) }
    }

    @Test
    fun overlayLeavesOtherAppsAlone() {
        assertEquals(Decision.PASS, decide(Key.OVERLAY, "com.netflix.ninja"))
        assertEquals(Decision.PASS, decide(Key.OVERLAY, me))
        assertEquals(Decision.PASS, decide(Key.OVERLAY, null))
    }

    @Test
    fun digitBuffer() {
        val b = DigitBuffer()
        assertNull(b.add(2))
        assertNull(b.add(0))
        assertNull(b.add(0))
        assertEquals(2001, b.add(1))
        assertTrue(b.isEmpty)
        assertNull(b.add(3))
        assertNull(b.add(4))
        assertEquals(34, b.flush())
        assertNull(b.flush())
        b.add(0)
        assertNull("0 is not a channel", b.flush())
    }
}
