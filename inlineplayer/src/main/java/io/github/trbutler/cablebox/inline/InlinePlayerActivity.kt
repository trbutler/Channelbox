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
 * DPAD up/down surf too (the page ignores them, and the arrow ring is what a viewer
 * reaches for first), BACK/GUIDE return to Cablebox. Everything else (media keys
 * included) goes to the page, whose player registers MediaSession handlers.
 *
 * DRM (media-key-system-access) and autoplay are pre-granted for watch.spectrum.net
 * and tv.youtube.com (A2277) only,
 * so no permission prompt ever reaches the viewer.
 */
class InlinePlayerActivity : Activity() {

    companion object {
        private const val TAG = "InlinePlayer"
        const val ACTION_TUNE = "io.github.trbutler.cablebox.INLINE_TUNE"
        const val ACTION_HARVEST = "io.github.trbutler.cablebox.inline.HARVEST"
        const val ACTION_DVR = "io.github.trbutler.cablebox.inline.DVR"
        const val EXTRA_PROVIDER = InlineTuneContract.EXTRA_PROVIDER
        const val EXTRA_PROVIDER_REF = InlineTuneContract.EXTRA_PROVIDER_REF
        const val EXTRA_YTT_ID = InlineTuneContract.EXTRA_YTT_ID
        const val EXTRA_PROVIDERS = InlineTuneContract.EXTRA_PROVIDERS
        const val EXTRA_PROVIDER_REFS = InlineTuneContract.EXTRA_PROVIDER_REFS
        const val EXTRA_TMSID = InlineTuneContract.EXTRA_TMSID
        const val EXTRA_NUMBERS = InlineTuneContract.EXTRA_NUMBERS
        const val EXTRA_TMSIDS = InlineTuneContract.EXTRA_TMSIDS
        const val EXTRA_NAMES = InlineTuneContract.EXTRA_NAMES
        const val EXTRA_INDEX = InlineTuneContract.EXTRA_INDEX
        const val EXTRA_URL = InlineTuneContract.EXTRA_URL
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"
        private const val SPECTRUM_HOST = "watch.spectrum.net"
        private const val SURF_DEBOUNCE_MS = 250L
        private const val DIGIT_COMMIT_FAST_MS = 150L
        private const val DIGIT_COMMIT_SLOW_MS = 1200L
        val FLASH_TOKEN = Object()

    }

    private var session: GeckoSession? = null
    private var geckoView: GeckoView? = null
    private var surfEntries: List<InlineTuneContract.SurfEntry> = emptyList()
    private var index: Int = 0
    private var freeNav = false

    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val digitBuffer = StringBuilder()
    private var digitTimeout: Runnable? = null
    private var pendingSurf: Runnable? = null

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
        val url = intent.getStringExtra(EXTRA_URL)
        val startKey = readTarget(intent)
        // Free-navigation mode only applies to raw EXTRA_URL launches (e.g. sign-in),
        // never structured guide tunes (Spectrum or YTT).
        freeNav = startKey == null && !url.isNullOrBlank()
        WarmSession.onActivityVisible(true)
        // Borrow the warm session (created by WarmService); never closed here.
        try {
            startService(Intent(this, WarmService::class.java).apply {
                if (startKey != null) {
                    putExtra(EXTRA_PROVIDER, startKey.provider)
                    putExtra(EXTRA_PROVIDER_REF, startKey.ref)
                    if (startKey.tmsidOrZero() > 0L) putExtra(EXTRA_TMSID, startKey.tmsidOrZero())
                }
            })
        } catch (e: Exception) { /* warm service is an optimization */ }
        val s = WarmSession.ensure(application, startKey)
        session = s
        geckoView = view
        view.setSession(s)
        if (startKey != null) tuneTo(startKey)
        else if (!url.isNullOrBlank()) WarmSession.loadUrl(url)
        if (intent.action == ACTION_HARVEST) WarmSession.harvest()
        if (intent.action == ACTION_DVR) WarmSession.dvrProbe()
    }

    override fun onStart() {
        super.onStart()
        WarmSession.onActivityVisible(true)
    }

    override fun onStop() {
        cancelPendingSurf()
        digitTimeout?.let { handler.removeCallbacks(it) }
        digitTimeout = null
        digitBuffer.setLength(0)
        WarmSession.onActivityVisible(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        cancelPendingSurf()
        readSurfList(intent)
        WarmSession.onActivityVisible(true)
        val target = readTarget(intent)
        val newUrl = intent.getStringExtra(EXTRA_URL)
        if (target != null) {
            freeNav = false
            tuneTo(target)
        } else if (!newUrl.isNullOrBlank()) {
            freeNav = true
            WarmSession.loadUrl(newUrl)
        }
        if (intent.action == ACTION_HARVEST) WarmSession.harvest()
        if (intent.action == ACTION_DVR) WarmSession.dvrProbe()
    }

    private fun readTarget(intent: Intent): InlineTuneContract.TuneKey? =
        InlineTuneContract.parseTarget(
            providerExtra = intent.getStringExtra(EXTRA_PROVIDER),
            providerRefExtra = intent.getStringExtra(EXTRA_PROVIDER_REF),
            yttIdExtra = intent.getStringExtra(EXTRA_YTT_ID),
            tmsidExtra = intent.getLongExtra(EXTRA_TMSID, 0L),
        )

    private fun readSurfList(intent: Intent) {
        surfEntries = InlineTuneContract.buildSurfEntries(
            numbers = intent.getIntArrayExtra(EXTRA_NUMBERS),
            providers = intent.getStringArrayExtra(EXTRA_PROVIDERS),
            providerRefs = intent.getStringArrayExtra(EXTRA_PROVIDER_REFS),
            legacyTmsids = intent.getLongArrayExtra(EXTRA_TMSIDS),
            names = intent.getStringArrayExtra(EXTRA_NAMES),
        )
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, maxOf(0, surfEntries.size - 1))
    }

    private fun cancelPendingSurf() {
        pendingSurf?.let { handler.removeCallbacks(it) }
        pendingSurf = null
    }

    private fun formatEntryLabel(entry: InlineTuneContract.SurfEntry): String =
        "${if (entry.number > 0) entry.number.toString() else ""} ${entry.name}".trim()

    private fun tuneTo(key: InlineTuneContract.TuneKey) {
        cancelPendingSurf()
        WarmSession.tune(key)
        val i = InlineTuneContract.findSurfIndex(surfEntries, key)
        if (i >= 0) {
            index = i
            flashStatus(formatEntryLabel(surfEntries[i]))
        }
    }

    private fun surf(delta: Int) {
        if (surfEntries.isEmpty()) return
        digitTimeout?.let { handler.removeCallbacks(it) }
        digitTimeout = null
        digitBuffer.setLength(0)
        index = InlineTuneContract.stepIndex(index, delta, surfEntries.size)
        val entry = surfEntries[index]
        // Update OSD immediately, debounce the actual tune so rapid CH+/CH- bursts
        // only tune the channel the viewer stops on.
        flashStatus(formatEntryLabel(entry))
        cancelPendingSurf()
        val target = entry.key
        val task = Runnable {
            pendingSurf = null
            WarmSession.tune(target)
        }
        pendingSurf = task
        handler.postDelayed(task, SURF_DEBOUNCE_MS)
    }

    private fun flashStatus(text: String) {
        statusView.text = text
        statusView.visibility = TextView.VISIBLE
        handler.removeCallbacksAndMessages(FLASH_TOKEN)
        handler.postAtTime({ statusView.visibility = TextView.GONE }, FLASH_TOKEN, android.os.SystemClock.uptimeMillis() + 2500)
    }

    private fun pushDigit(d: Int) {
        cancelPendingSurf()
        digitBuffer.append(d)
        val prefix = digitBuffer.toString()
        flashStatus(prefix)
        digitTimeout?.let { handler.removeCallbacks(it) }
        val commit = Runnable {
            digitTimeout = null
            val num = digitBuffer.toString().toIntOrNull()
            digitBuffer.setLength(0)
            if (num != null) {
                val i = InlineTuneContract.findSurfByNumber(surfEntries, num)
                if (i >= 0) tuneTo(surfEntries[i].key) else flashStatus("$num not available inline")
            }
        }
        digitTimeout = commit
        val num = prefix.toIntOrNull()
        val exactMatch = num != null && InlineTuneContract.findSurfByNumber(surfEntries, num) >= 0
        val hasLonger = surfEntries.any { e ->
            val s = e.number.toString()
            s.length > prefix.length && s.startsWith(prefix)
        }
        handler.postDelayed(commit, if (exactMatch && !hasLonger) DIGIT_COMMIT_FAST_MS else DIGIT_COMMIT_SLOW_MS)
    }

    // The harness gets input FIRST: GeckoView consumes digit keys as web content
    // input before onKeyDown ever runs, which is why the digit handler below used
    // to be dead code. dispatchKeyEvent sits ahead of the view hierarchy, so the
    // harness keys are claimed here (act on DOWN, swallow the matching UP).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Free-navigation mode (EXTRA_URL, e.g. the YouTube TV sign-in): the page
        // owns the keyboard -- digits are password characters there, not channel
        // numbers. Only the exit keys stay with the harness.
        if (freeNav && !isExitKey(event.keyCode)) return super.dispatchKeyEvent(event)
        if (isHarnessKey(event.keyCode)) {
            val isDigit = event.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
                event.keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9
            if (event.action == KeyEvent.ACTION_DOWN && (!isDigit || event.repeatCount == 0)) {
                harnessKey(event.keyCode)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isExitKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV -> true
        else -> false
    }

    private fun isHarnessKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV, KeyEvent.KEYCODE_BACK -> true
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> true
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> true
        else -> false
    }

    private fun harnessKey(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> { surf(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { surf(-1); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { surf(1); return true }
            KeyEvent.KEYCODE_PAGE_DOWN -> { surf(-1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { surf(1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { surf(-1); return true }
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
        return false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Reached only for keys dispatchKeyEvent did not claim.
        return if (harnessKey(keyCode)) true else super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        cancelPendingSurf()
        digitTimeout?.let { handler.removeCallbacks(it) }
        digitTimeout = null
        handler.removeCallbacksAndMessages(FLASH_TOKEN)
        // The session belongs to WarmSession: detach the view, keep the page alive.
        try { geckoView?.releaseSession() } catch (e: Exception) { /* not attached */ }
        geckoView = null
        session = null
        super.onDestroy()
    }
}
