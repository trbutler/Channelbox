package io.github.axon07.channelbox

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import android.content.res.Configuration
import android.view.KeyEvent
import io.github.axon07.channelbox.system.AutoFrameRate
import io.github.axon07.channelbox.system.ControlService
import io.github.axon07.channelbox.system.RemoteAccessibilityService
import io.github.axon07.channelbox.system.SetTopBox
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import io.github.axon07.channelbox.ui.ChannelboxTheme
import io.github.axon07.channelbox.ui.TvApp
import io.github.axon07.channelbox.ui.TvViewModel

class MainActivity : ComponentActivity() {

    private val vm: TvViewModel by viewModels()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // CB-18: keep the Spectrum web session warm on the last-watched channel
        // (only when Spectrum Inline mode is active, so YTTV/Native users don't
        // pay GeckoView RAM overhead).
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val s = runCatching { container.settings.current() }.getOrNull() ?: return@launch
            if (s.provider != io.github.axon07.channelbox.data.Provider.SPECTRUM ||
                s.spectrumMode != io.github.axon07.channelbox.data.SpectrumMode.INLINE
            ) return@launch
            val target = runCatching {
                val last = container.settings.lastChannel()
                io.github.axon07.channelbox.data.ExternalChannel.parse(last?.streamUrl)
                    ?.resolveInlineTarget(s.provider)
            }.getOrNull()
            prewarmInline(applicationContext, target)
        }
        // CB-13: the resident control service - the web remote's production pipe,
        // so the box never needs a debug-bridge tunnel to be controlled.
        ControlService.handler = controlHandler
        ControlService.start(applicationContext)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        setContent {
            ChannelboxTheme {
                TvApp(vm)
            }
        }
        if (savedInstanceState == null) handleRemote(intent)
        // Auto frame rate: follow the playing video's frame rate when switched on (waits a moment
        // so flicking through channels doesn't make the TV switch modes for every one).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(vm.player.frameRate, vm.settings) { fps, s -> if (s?.autoFrameRate == true) fps else 0f }
                    .distinctUntilChanged()
                    .collectLatest { fps ->
                        if (fps > 0f) delay(1_500)
                        AutoFrameRate.apply(this@MainActivity, fps)
                    }
            }
        }
    }

    /**
     * Full screen on phones and tablets too: the status bar and the navigation bar (Home, Back,
     * recent apps) stay hidden; a swipe in from the edge shows them for a moment.
     */
    private fun hideSystemBars() {
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleRemote(intent)
    }

    /**
     * CB-13: commands from the resident control service, in the app's own terms.
     * Tunes and guide requests go out as the same self-delivered intent the
     * accessibility service uses, so they behave the same from every surface.
     */
    private val controlHandler = object : ControlService.Handler {
        override fun stateJson(): String {
            val cur = vm.current.value
            return org.json.JSONObject()
                .put("service", "cb13")
                .put("app", "cablebox")
                .put("foreground", onScreen)
                .put("channel", cur?.number ?: org.json.JSONObject.NULL)
                .put("name", cur?.name ?: "")
                .toString()
        }

        override fun tune(number: Int) {
            if (onScreen) vm.remote(RemoteAccessibilityService.CMD_NUMBER, number)
            else frontIntent(RemoteAccessibilityService.CMD_NUMBER, number)
        }

        override fun guide() {
            if (onScreen) vm.remote(RemoteAccessibilityService.CMD_GUIDE, 0)
            else frontIntent(RemoteAccessibilityService.CMD_GUIDE, 0)
        }

        override fun key(key: String): String? {
            when (key) {
                "channelup" -> { vm.remote(RemoteAccessibilityService.CMD_ZAP, 1); return null }
                "channeldown" -> { vm.remote(RemoteAccessibilityService.CMD_ZAP, -1); return null }
                "last" -> { vm.remote(RemoteAccessibilityService.CMD_LAST, 0); return null }
                "guide" -> { mainHandler.post { guide() }; return null }
            }
            val code = KEY_CODES[key] ?: return "unknown key: $key"
            if (!onScreen) return "Cablebox is not on screen"
            var sent = false
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                runCatching {
                    dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                    sent = true
                }
                latch.countDown()
            }
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            return if (sent) null else "key not delivered"
        }

        private fun frontIntent(command: String, value: Int) {
            val intent = Intent(this@MainActivity, MainActivity::class.java)
                .setAction(RemoteAccessibilityService.ACTION_REMOTE)
                .putExtra(RemoteAccessibilityService.EXTRA_COMMAND, command)
                .putExtra(RemoteAccessibilityService.EXTRA_VALUE, value)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { startActivity(intent) }
        }
    }

    override fun onDestroy() {
        if (ControlService.handler === controlHandler) ControlService.handler = null
        super.onDestroy()
    }

    /** Cablebox: a remote key pressed while another app was on screen (see RemoteAccessibilityService). */
    private fun handleRemote(intent: Intent?) {
        if (intent?.action != RemoteAccessibilityService.ACTION_REMOTE) return
        val command = intent.getStringExtra(RemoteAccessibilityService.EXTRA_COMMAND) ?: return
        vm.remote(command, intent.getIntExtra(RemoteAccessibilityService.EXTRA_VALUE, 0))
    }

    // The keyboard, a dialog or the share sheet can bring the bars back: hide them again.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** Home pressed while watching: keep playing in a small window if that's switched on. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (vm.settings.value?.pipOnLeave == true && vm.current.value != null && vm.player.exo.isPlaying) {
            SetTopBox.enterPip(this)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        vm.inPip.value = isInPictureInPictureMode
    }

    override fun onStart() {
        super.onStart()
        onScreen = true
        vm.onForeground()
        vm.resumePendingUpdate()
    }

    override fun onStop() {
        // Stop the stream when the user leaves (Home, screensaver) so it doesn't keep downloading.
        onScreen = false
        vm.onBackground()
        super.onStop()
    }

    companion object {
        /** True while Channelbox is on screen (so boot / wake don't start it twice). */
        @Volatile
        var onScreen = false

        /** CB-18 / A2277: start the inline player's warm service on [target] (or its default when null). */
        fun prewarmInline(
            context: android.content.Context,
            target: io.github.axon07.channelbox.data.InlineTarget? = null,
        ) {
            runCatching {
                val warm = Intent("io.github.trbutler.cablebox.inline.PREWARM")
                    .setClassName(
                        "io.github.trbutler.cablebox.inline",
                        "io.github.trbutler.cablebox.inline.WarmService"
                    )
                if (target != null) {
                    warm.putExtra("provider", target.provider.key)
                    warm.putExtra("provider_ref", target.ref)
                    if (target.provider == io.github.axon07.channelbox.data.InlineProvider.SPECTRUM && target.tmsid > 0L) {
                        warm.putExtra("tmsid", target.tmsid)
                    } else if (target.provider == io.github.axon07.channelbox.data.InlineProvider.YTT) {
                        warm.putExtra("ytt_id", target.ref)
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(warm)
                else context.startService(warm)
            }
        }

        /** Legacy overload for callers passing a Spectrum tmsGuideId directly. */
        fun prewarmInline(context: android.content.Context, tmsid: Long?) {
            val target = tmsid?.takeIf { it > 0L }?.let {
                io.github.axon07.channelbox.data.InlineTarget(
                    io.github.axon07.channelbox.data.InlineProvider.SPECTRUM,
                    it.toString(),
                )
            }
            prewarmInline(context, target)
        }

        /** CB-13: key names the control service can send as real key presses. */
        private val KEY_CODES = mapOf(
            "up" to KeyEvent.KEYCODE_DPAD_UP,
            "down" to KeyEvent.KEYCODE_DPAD_DOWN,
            "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "ok" to KeyEvent.KEYCODE_DPAD_CENTER,
            "center" to KeyEvent.KEYCODE_DPAD_CENTER,
            "back" to KeyEvent.KEYCODE_BACK,
            "home" to KeyEvent.KEYCODE_HOME,
            "menu" to KeyEvent.KEYCODE_MENU,
            "0" to KeyEvent.KEYCODE_0, "1" to KeyEvent.KEYCODE_1, "2" to KeyEvent.KEYCODE_2,
            "3" to KeyEvent.KEYCODE_3, "4" to KeyEvent.KEYCODE_4, "5" to KeyEvent.KEYCODE_5,
            "6" to KeyEvent.KEYCODE_6, "7" to KeyEvent.KEYCODE_7, "8" to KeyEvent.KEYCODE_8,
            "9" to KeyEvent.KEYCODE_9,
        )
    }
}
