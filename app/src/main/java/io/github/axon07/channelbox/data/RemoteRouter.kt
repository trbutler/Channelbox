package io.github.axon07.channelbox.data

import android.view.KeyEvent

/**
 * Cablebox: what the remote-control accessibility service does with a key pressed while another app
 * is on screen. Android lets it intercept keys but never inject them into other apps, so Spectrum
 * keeps its own digits and CH± (pass-through) while we watch which channel it went to.
 */
object RemoteRouter {

    enum class Key { CHANNEL_UP, CHANNEL_DOWN, LAST, GUIDE, INFO, DIGIT, OVERLAY, OTHER }

    enum class Decision {
        /** Leave the key to the app on screen. */
        PASS,
        /** Leave it to the app on screen, but note it (Spectrum tuning its own number). */
        OBSERVE,
        /** Swallow it and handle it in Cablebox. */
        CONSUME,
    }

    /** Apps that are "watching TV" for our lineup: keys there belong to the channel lineup. */
    val tunerApps: Set<String> = setOf(KnownApps.YOUTUBE_TV, KnownApps.SPECTRUM) + KnownApps.aliases.values.flatten()

    fun key(keyCode: Int): Key = when (keyCode) {
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> Key.CHANNEL_UP
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> Key.CHANNEL_DOWN
        KeyEvent.KEYCODE_LAST_CHANNEL -> Key.LAST
        KeyEvent.KEYCODE_GUIDE -> Key.GUIDE
        KeyEvent.KEYCODE_INFO -> Key.INFO
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9, in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> Key.DIGIT
        // Overlay trigger: the onn remote's star key. Single mapping point: if the on-box
        // survey finds the star sends another code, change it here.
        KeyEvent.KEYCODE_STAR -> Key.OVERLAY
        else -> Key.OTHER
    }

    fun digit(keyCode: Int): Int =
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0) keyCode - KeyEvent.KEYCODE_NUMPAD_0 else keyCode - KeyEvent.KEYCODE_0

    /**
     * Key codes the guide overlay drives while it is showing (move, tune, close, digits).
     * The service consumes ACTION_UP only for these; every other key (volume, power, home)
     * passes through untouched so release handling in the provider keeps working.
     */
    fun overlayHandles(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_STAR,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_LAST_CHANNEL -> true
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9, in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> true
        else -> false
    }

    fun decide(key: Key, foreground: String?, ownPackage: String, provider: Provider): Decision = when {
        key == Key.OTHER || foreground == null -> Decision.PASS
        // GUIDE always opens our grid. Google TV sends it Home before we see it, even in Cablebox,
        // so we take it everywhere and bring the guide back on top.
        key == Key.GUIDE -> Decision.CONSUME
        // The guide overlay opens over the TV apps only; elsewhere the trigger key is left alone.
        key == Key.OVERLAY -> if (foreground in tunerApps) Decision.CONSUME else Decision.PASS
        foreground == ownPackage -> Decision.PASS
        // Outside the TV apps (Netflix, Settings…) everything else is left alone.
        foreground !in tunerApps || key == Key.INFO -> Decision.PASS
        // Spectrum tunes its own numbers and CH±; LAST stays ours (our lineup's previous channel).
        foreground == KnownApps.SPECTRUM && provider == Provider.SPECTRUM && key != Key.LAST -> Decision.OBSERVE
        else -> Decision.CONSUME
    }
}

/** Collects typed digits into a channel number: complete at [maxDigits] or when the caller's timer runs out. */
class DigitBuffer(private val maxDigits: Int = 4) {
    private val digits = StringBuilder()

    val isEmpty: Boolean get() = digits.isEmpty()

    /** Adds a digit; returns the number once [maxDigits] are in, else null (wait for more or [flush]). */
    fun add(digit: Int): Int? {
        digits.append(digit)
        return if (digits.length >= maxDigits) flush() else null
    }

    fun flush(): Int? = digits.toString().toIntOrNull()?.takeIf { it > 0 }.also { digits.clear() }
}
