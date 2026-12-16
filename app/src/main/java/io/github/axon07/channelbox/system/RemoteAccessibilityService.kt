package io.github.axon07.channelbox.system

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import io.github.axon07.channelbox.App
import io.github.axon07.channelbox.MainActivity
import io.github.axon07.channelbox.data.DigitBuffer
import io.github.axon07.channelbox.data.Provider
import io.github.axon07.channelbox.data.RemoteRouter
import io.github.axon07.channelbox.data.RemoteRouter.Decision
import io.github.axon07.channelbox.data.RemoteRouter.Key
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/**
 * Cablebox: makes CH±, LAST, GUIDE and the number keys work while YouTube TV, Spectrum or the MLB
 * app is on screen, and reclaims GUIDE from Google TV everywhere. Turned on in Android's
 * Accessibility settings (Settings → Remote control in other apps). See [RemoteRouter] for which
 * keys are taken and which pass through.
 */
class RemoteAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private val digits = DigitBuffer()
    private var observing = false
    @Volatile private var foreground: String? = null
    @Volatile private var provider = Provider.DEFAULT
    private val commit = Runnable { digits.flush()?.let { number(it) } }

    override fun onServiceConnected() {
        scope.launch { (application as App).container.settings.flow.collect { provider = it.provider } }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // Our own toasts and overlays aren't an app switch.
        if (pkg != "android" && pkg != "com.android.systemui") foreground = pkg
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val key = RemoteRouter.key(event.keyCode)
        if (key == Key.OTHER) return false
        // The app on screen: the last window change, or ask (e.g. right after the service started).
        val fg = rootInActiveWindow?.packageName?.toString() ?: foreground
        val decision = RemoteRouter.decide(key, fg, packageName, provider)
        if (event.action == KeyEvent.ACTION_DOWN) Log.d(TAG, "$key in $fg: $decision")
        if (decision == Decision.PASS) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) handle(key, event.keyCode, decision == Decision.OBSERVE)
        return decision == Decision.CONSUME
    }

    private fun handle(key: Key, keyCode: Int, observe: Boolean) {
        when (key) {
            Key.DIGIT -> {
                observing = observe
                handler.removeCallbacks(commit)
                val done = digits.add(RemoteRouter.digit(keyCode))
                if (done != null) number(done) else handler.postDelayed(commit, DIGIT_TIMEOUT_MS)
            }
            // Spectrum surfing its own channels: we can't tell where it landed, so just let it.
            Key.CHANNEL_UP -> if (!observe) command(CMD_ZAP, 1)
            Key.CHANNEL_DOWN -> if (!observe) command(CMD_ZAP, -1)
            Key.LAST -> command(CMD_LAST)
            // Google TV still sends GUIDE to its Home screen first: open our guide on top of it.
            Key.GUIDE -> handler.postDelayed({ command(CMD_GUIDE) }, GUIDE_DELAY_MS)
            Key.INFO, Key.OTHER -> Unit
        }
    }

    private fun number(n: Int) {
        // Spectrum already got the digits: only tell Cablebox, which takes over if it isn't a Spectrum number.
        if (observing) observedFlow.tryEmit(n) else command(CMD_NUMBER, n)
    }

    private fun command(cmd: String, value: Int = 0) {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_REMOTE)
            .putExtra(EXTRA_COMMAND, cmd)
            .putExtra(EXTRA_VALUE, value)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(intent) }
    }

    override fun onDestroy() {
        handler.removeCallbacks(commit)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_REMOTE = "io.github.axon07.channelbox.REMOTE"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_VALUE = "value"
        const val CMD_ZAP = "zap"
        const val CMD_NUMBER = "number"
        const val CMD_LAST = "last"
        const val CMD_GUIDE = "guide"
        private const val DIGIT_TIMEOUT_MS = 1_500L
        private const val GUIDE_DELAY_MS = 800L
        private const val TAG = "CableboxRemote"

        private val observedFlow = MutableSharedFlow<Int>(extraBufferCapacity = 4)

        /** Numbers typed straight into Spectrum (pass-through), for Cablebox to follow. */
        val observedNumbers: SharedFlow<Int> get() = observedFlow

        fun isEnabled(context: Context): Boolean {
            val me = ComponentName(context, RemoteAccessibilityService::class.java).flattenToString()
            val on = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return on.split(':').any { it.equals(me, ignoreCase = true) }
        }

        fun openSettings(context: Context) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
