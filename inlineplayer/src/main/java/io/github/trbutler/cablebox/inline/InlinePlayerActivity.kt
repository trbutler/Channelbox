package io.github.trbutler.cablebox.inline

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.TextView
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView

/**
 * CB-18: Spectrum inline player. Hosts watch.spectrum.net in GeckoView and tunes by URL
 * (https://watch.spectrum.net/livetv?tmsid=<tmsGuideId> — proven in the Dec 22 spike).
 *
 * The harness owns the keys, like everywhere else in Cablebox: CHANNEL_UP/DOWN surf the
 * web-capable channel list passed in the launch intent, digits tune by channel number,
 * BACK/GUIDE return to Cablebox. Everything else (media keys included) goes to the page,
 * whose player registers MediaSession handlers.
 *
 * DRM (media-key-system-access) and autoplay are pre-granted for watch.spectrum.net only,
 * so no permission prompt ever reaches the viewer.
 */
class InlinePlayerActivity : Activity() {

    companion object {
        private const val TAG = "InlinePlayer"
        const val ACTION_TUNE = "io.github.trbutler.cablebox.INLINE_TUNE"
        const val EXTRA_TMSID = "tmsid"
        const val EXTRA_NUMBERS = "numbers"
        const val EXTRA_TMSIDS = "tmsids"
        const val EXTRA_NAMES = "names"
        const val EXTRA_INDEX = "index"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"
        private const val SPECTRUM_HOST = "watch.spectrum.net"
        val FLASH_TOKEN = Object()

        @Volatile
        private var runtime: GeckoRuntime? = null

        fun runtime(app: android.app.Application): GeckoRuntime =
            runtime ?: synchronized(this) {
                runtime ?: GeckoRuntime.create(
                    app,
                    GeckoRuntimeSettings.Builder()
                        .javaScriptEnabled(true)
                        .consoleOutput(false)
                        .build()
                ).also { runtime = it }
            }
    }

    private var session: GeckoSession? = null
    private var numbers: IntArray = IntArray(0)
    private var tmsids: LongArray = LongArray(0)
    private var names: Array<String> = emptyArray()
    private var index: Int = 0

    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val digitBuffer = StringBuilder()
    private var digitTimeout: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        val view = GeckoView(this)
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        statusView = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x99000000.toInt())
            textSize = 20f
            setPadding(32, 16, 32, 16)
            visibility = TextView.GONE
        }
        root.addView(statusView, FrameLayout.LayoutParams(-2, -2).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
            topMargin = 48
        })
        setContentView(root)

        readSurfList(intent)
        val s = GeckoSession(
            GeckoSessionSettings.Builder()
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
                .userAgentOverride(DESKTOP_UA)
                .build()
        )
        session = s
        s.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(session: GeckoSession, perm: GeckoSession.PermissionDelegate.ContentPermission): GeckoResult<Int>? {
                val host = try { android.net.Uri.parse(perm.uri).host } catch (e: Exception) { null }
                val grant = host == SPECTRUM_HOST && perm.permission in intArrayOf(
                    GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS,
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE
                )
                Log.i(TAG, "PERM ${if (grant) "GRANT" else "DENY"} permission=${perm.permission} host=$host")
                return GeckoResult.fromValue(
                    if (grant) GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                    else GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                )
            }
        }
        s.open(runtime(application))
        view.setSession(s)
        val start = intent.getLongExtra(EXTRA_TMSID, 0L)
        if (start > 0) tuneTo(tmsid = start)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readSurfList(intent)
        val target = intent.getLongExtra(EXTRA_TMSID, 0L)
        if (target > 0) tuneTo(tmsid = target)
    }

    private fun readSurfList(intent: Intent) {
        numbers = intent.getIntArrayExtra(EXTRA_NUMBERS) ?: IntArray(0)
        tmsids = intent.getLongArrayExtra(EXTRA_TMSIDS) ?: LongArray(0)
        names = intent.getStringArrayExtra(EXTRA_NAMES) ?: emptyArray()
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, maxOf(0, tmsids.size - 1))
    }

    private fun tuneTo(tmsid: Long) {
        val url = "https://$SPECTRUM_HOST/livetv?tmsid=$tmsid"
        Log.i(TAG, "TUNE $url")
        session?.loadUri(url)
        val i = tmsids.indexOf(tmsid)
        if (i >= 0) {
            index = i
            flashStatus("${numbers.getOrNull(i) ?: ""} ${names.getOrNull(i) ?: ""}".trim())
        }
    }

    private fun surf(delta: Int) {
        if (tmsids.isEmpty()) return
        index = ((index + delta) % tmsids.size + tmsids.size) % tmsids.size
        tuneTo(tmsids[index])
    }

    private fun flashStatus(text: String) {
        statusView.text = text
        statusView.visibility = TextView.VISIBLE
        handler.removeCallbacksAndMessages(FLASH_TOKEN)
        handler.postAtTime({ statusView.visibility = TextView.GONE }, FLASH_TOKEN, android.os.SystemClock.uptimeMillis() + 2500)
    }

    private fun pushDigit(d: Int) {
        digitBuffer.append(d)
        flashStatus(digitBuffer.toString())
        digitTimeout?.let { handler.removeCallbacks(it) }
        val commit = Runnable {
            val num = digitBuffer.toString().toIntOrNull()
            digitBuffer.setLength(0)
            if (num != null) {
                val i = numbers.indexOf(num)
                if (i >= 0) tuneTo(tmsids[i]) else flashStatus("$num not available inline")
            }
        }
        digitTimeout = commit
        handler.postDelayed(commit, 1200)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> { surf(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { surf(-1); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { surf(1); return true }
            KeyEvent.KEYCODE_PAGE_DOWN -> { surf(-1); return true }
            KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV -> { finish(); return true }
            KeyEvent.KEYCODE_BACK -> { finish(); return true }
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            pushDigit(keyCode - KeyEvent.KEYCODE_0)
            return true
        }
        if (keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9) {
            pushDigit(keyCode - KeyEvent.KEYCODE_NUMPAD_0)
            return true
        }
        // Media keys, DPAD, everything else: the page's player handles them.
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        try { session?.close() } catch (e: Exception) { /* already closed */ }
        session = null
        super.onDestroy()
    }
}
