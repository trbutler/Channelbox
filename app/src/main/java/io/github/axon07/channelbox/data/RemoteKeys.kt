package io.github.axon07.channelbox.data

import android.view.KeyEvent

/**
 * Remote buttons that can be given another job while watching TV full screen (Settings → Remote
 * control), like TiviMate. [hold] = the action for holding the button down rather than pressing it.
 */
enum class RemoteButton(val label: String, val keys: Set<Int>, val hold: Boolean = false) {
    BACK("Back", setOf(KeyEvent.KEYCODE_BACK)),
    BACK_HOLD("Back – hold", setOf(KeyEvent.KEYCODE_BACK), hold = true),
    OK("OK", setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)),
    OK_HOLD("OK – hold", setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER), hold = true),
    UP("▲ Up", setOf(KeyEvent.KEYCODE_DPAD_UP)),
    DOWN("▼ Down", setOf(KeyEvent.KEYCODE_DPAD_DOWN)),
    LEFT("◀ Left", setOf(KeyEvent.KEYCODE_DPAD_LEFT)),
    RIGHT("▶ Right", setOf(KeyEvent.KEYCODE_DPAD_RIGHT)),
    CHANNEL_UP("Channel +", setOf(KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP)),
    CHANNEL_DOWN("Channel −", setOf(KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)),
    MENU("Menu", setOf(KeyEvent.KEYCODE_MENU)),
    INFO("Info", setOf(KeyEvent.KEYCODE_INFO)),
    GUIDE("Guide", setOf(KeyEvent.KEYCODE_GUIDE)),
    PLAY_PAUSE("Play / Pause", setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)),
    REWIND("◀◀ Rewind", setOf(KeyEvent.KEYCODE_MEDIA_REWIND)),
    FAST_FORWARD("▶▶ Fast forward", setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)),
    STOP("Stop", setOf(KeyEvent.KEYCODE_MEDIA_STOP)),
    RED("Red", setOf(KeyEvent.KEYCODE_PROG_RED)),
    GREEN("Green", setOf(KeyEvent.KEYCODE_PROG_GREEN)),
    YELLOW("Yellow", setOf(KeyEvent.KEYCODE_PROG_YELLOW)),
    BLUE("Blue", setOf(KeyEvent.KEYCODE_PROG_BLUE)),
    ;

    companion object {
        /** The press (not hold) button for a key code. */
        fun forKey(code: Int): RemoteButton? = entries.firstOrNull { !it.hold && code in it.keys }

        /** All key codes the remote settings can take over. */
        val allKeys: Set<Int> = entries.flatMap { it.keys }.toSet()
    }
}

/** What a remote button does. [DEFAULT] = what Channelbox normally does with it. */
enum class RemoteAction(val label: String) {
    DEFAULT("Default"),
    NOTHING("Nothing"),
    EXIT("Exit Channelbox"),
    CHANNEL_UP("Next channel"),
    CHANNEL_DOWN("Previous channel in the list"),
    LAST_CHANNEL("Last channel watched"),
    CHANNEL_LIST("Channel list"),
    GUIDE("TV guide"),
    GROUPS("Groups menu"),
    INFO("Show / hide info"),
    OPTIONS("Options menu"),
    SEARCH("Search"),
    FAVOURITE("Add / remove favorite"),
    PLAY_PAUSE("Pause / resume live TV"),
    REWIND("Rewind"),
    FAST_FORWARD("Fast forward"),
    LIVE("Back to live"),
    RECORD("Record"),
    CAPTIONS("Subtitles on / off"),
    MULTIVIEW("Multi-view"),
    SETTINGS("Settings"),
}

/** What a button does by default, in words (shown next to "Default"). */
fun RemoteButton.defaultLabel(): String = when (this) {
    RemoteButton.BACK -> "TV guide"
    RemoteButton.BACK_HOLD -> "Nothing"
    RemoteButton.OK -> "Show the controls"
    RemoteButton.OK_HOLD -> "Options menu"
    RemoteButton.UP -> "Next channel"
    RemoteButton.DOWN -> "Previous channel in the list"
    RemoteButton.LEFT -> "Channel list"
    RemoteButton.RIGHT -> "Last channel watched"
    RemoteButton.CHANNEL_UP -> "Next channel"
    RemoteButton.CHANNEL_DOWN -> "Previous channel in the list"
    RemoteButton.MENU -> "Options menu"
    RemoteButton.INFO -> "Show / hide info"
    RemoteButton.GUIDE -> "TV guide"
    RemoteButton.PLAY_PAUSE -> "Pause / resume live TV"
    RemoteButton.REWIND -> "Rewind"
    RemoteButton.FAST_FORWARD -> "Fast forward"
    RemoteButton.STOP -> "Back to live"
    RemoteButton.GREEN -> "Multi-view"
    RemoteButton.RED, RemoteButton.YELLOW, RemoteButton.BLUE -> "Nothing"
}
