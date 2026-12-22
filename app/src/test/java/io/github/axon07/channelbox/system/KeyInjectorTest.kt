package io.github.axon07.channelbox.system

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

/** CB-13: the injector's digit mapping and one-shot shell command. */
class KeyInjectorTest {

    @Test
    fun digitsMapToKeycodes() {
        assertEquals(listOf(KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_6), KeyInjector.digitKeycodes(26))
        assertEquals(listOf(KeyEvent.KEYCODE_4), KeyInjector.digitKeycodes(4))
        assertEquals(
            listOf(KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_6),
            KeyInjector.digitKeycodes(696),
        )
    }

    @Test
    fun shellCommandTypesAllDigitsInOneInvocation() {
        assertEquals(
            "shell:input keyevent 9;input keyevent 13",
            KeyInjector.shellCommand(listOf(KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_6)),
        )
    }

    @Test
    fun shellCommandSingleKeyHasNoSeparator() {
        assertEquals("shell:input keyevent 166", KeyInjector.shellCommand(listOf(KeyEvent.KEYCODE_CHANNEL_UP)))
    }
}
