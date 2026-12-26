package io.github.trbutler.cablebox.inline

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import java.util.concurrent.atomic.AtomicInteger

/**
 * CB-18 warm session: one GeckoRuntime + one GeckoSession for watch.spectrum.net,
 * created by WarmService and kept alive for the life of the process. The player
 * activity borrows the session; it never closes it.
 *
 * When the page's CBridge control port is live, channel hops try an in-page SPA
 * route change first (with a bounded loadUri fallback so playback never stalls).
 * While the player activity is in the background, `<video>` is paused via CBridge
 * so the SPA stays hot in RAM without decoding HD DRM video behind the guide.
 */
object WarmSession {
    private const val TAG = "InlinePlayer"
    const val SPECTRUM_HOST = "watch.spectrum.net"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"
    private const val SPA_FALLBACK_MS = 750L
    private const val PREWARM_PAUSE_DELAY_MS = 3_000L

    @Volatile private var runtime: GeckoRuntime? = null
    @Volatile var session: GeckoSession? = null
        private set
    @Volatile var currentTmsid: Long = 0L
        private set
    @Volatile var loaded: Boolean = false
        private set
    @Volatile private var activityVisible: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tuneSeq = AtomicInteger(0)
    private val ackedSeq = AtomicInteger(0)
    private var pendingFallback: Runnable? = null
    private var pendingPrewarmPause: Runnable? = null

    init {
        CBridge.onTuneAck = { seq, tmsid, via, ms ->
            mainHandler.post {
                if (seq == tuneSeq.get()) {
                    ackedSeq.set(seq)
                    pendingFallback?.let { mainHandler.removeCallbacks(it) }
                    pendingFallback = null
                    Log.i(TAG, "TUNE spa-ok tmsid=$tmsid via=$via in ${ms}ms")
                }
            }
        }
        CBridge.onNoContent = { seq, cmd, reason ->
            if (cmd == "tune") {
                mainHandler.post {
                    val fb = pendingFallback
                    if (seq == tuneSeq.get() && fb != null) {
                        Log.i(TAG, "TUNE spa-fast-fallback reason=$reason (seq=$seq)")
                        mainHandler.removeCallbacks(fb)
                        pendingFallback = null
                        fb.run()
                    }
                }
            }
        }
        CBridge.onPortReady = {
            mainHandler.post {
                if (!activityVisible) {
                    // Prewarmed behind the guide: let the SPA finish booting, then
                    // pause <video> so the session stays warm without burning decode.
                    scheduleBackgroundPause(PREWARM_PAUSE_DELAY_MS)
                } else {
                    CBridge.resumeVideo()
                }
            }
        }
    }

    private fun cancelFallback() {
        pendingFallback?.let { mainHandler.removeCallbacks(it) }
        pendingFallback = null
    }

    private fun cancelBackgroundPause() {
        pendingPrewarmPause?.let { mainHandler.removeCallbacks(it) }
        pendingPrewarmPause = null
    }

    private fun scheduleBackgroundPause(delayMs: Long) {
        cancelBackgroundPause()
        val task = Runnable {
            pendingPrewarmPause = null
            if (!activityVisible) CBridge.pauseVideo()
        }
        pendingPrewarmPause = task
        mainHandler.postDelayed(task, delayMs)
    }

    fun onActivityVisible(visible: Boolean) {
        activityVisible = visible
        mainHandler.post {
            if (visible) {
                cancelBackgroundPause()
                CBridge.resumeVideo()
            } else {
                // Keep the GeckoSession + Spectrum SPA warm, just stop decoding video.
                CBridge.pauseVideo()
            }
        }
    }

    fun runtime(app: Application): GeckoRuntime =
        runtime ?: synchronized(this) {
            val debuggable = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            runtime ?: GeckoRuntime.create(
                app,
                GeckoRuntimeSettings.Builder()
                    .javaScriptEnabled(true)
                    // Gate noisy page console IPC to debug builds; CBridge forwards
                    // harvest/dvr/control progress to logcat directly via native messaging.
                    .consoleOutput(debuggable)
                    .build()
            ).also { runtime = it; CBridge.install(app, it) }
        }

    @Synchronized
    fun ensure(app: Application, startTmsid: Long): GeckoSession {
        session?.let { return it }
        val s = GeckoSession(
            GeckoSessionSettings.Builder()
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
                .userAgentOverride(DESKTOP_UA)
                .build()
        )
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
        s.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                Log.i(TAG, "NAV loc=${safeOriginPath(url)} gesture=$hasUserGesture")
            }
        }
        s.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                Log.i(TAG, "NAV start ${safeOriginPath(url)}")
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                Log.i(TAG, "NAV stop ok=$success")
            }
        }
        s.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) {
                Log.e(TAG, "CONTENT process crashed")
            }

            override fun onKill(session: GeckoSession) {
                Log.e(TAG, "CONTENT process killed")
            }
        }
        s.open(runtime(app))
        session = s
        CBridge.attachSession(s)
        if (startTmsid > 0) tune(startTmsid)
        return s
    }

    private fun safeOriginPath(url: String?): String {
        if (url.isNullOrBlank()) return "(no-url)"
        return try {
            val u = android.net.Uri.parse(url)
            val scheme = u.scheme ?: ""
            val host = u.host ?: ""
            val path = u.path ?: ""
            if (host.isNotEmpty()) "$scheme://$host$path" else "$scheme:$path"
        } catch (e: Exception) {
            "(unparseable)"
        }
    }

    @Synchronized
    fun tune(tmsid: Long) {
        val s = session ?: return
        if (tmsid == currentTmsid && loaded) {
            Log.i(TAG, "TUNE skip (already on $tmsid)")
            if (activityVisible) CBridge.resumeVideo()
            return
        }
        val url = "https://$SPECTRUM_HOST/livetv?tmsid=$tmsid"
        val seq = tuneSeq.incrementAndGet()
        mainHandler.post { cancelFallback() }
        if (loaded && CBridge.hasLivePort() && CBridge.spaTune(tmsid, seq)) {
            Log.i(TAG, "TUNE spa-try $url (seq=$seq)")
            currentTmsid = tmsid
            val fallback = Runnable {
                if (tuneSeq.get() == seq && ackedSeq.get() != seq) {
                    pendingFallback = null
                    Log.i(TAG, "TUNE spa-fallback->loadUri $url (seq=$seq)")
                    s.loadUri(url)
                }
            }
            mainHandler.post {
                cancelFallback()
                if (tuneSeq.get() == seq && ackedSeq.get() != seq) {
                    pendingFallback = fallback
                    mainHandler.postDelayed(fallback, SPA_FALLBACK_MS)
                }
            }
            return
        }
        Log.i(TAG, "TUNE $url")
        currentTmsid = tmsid
        loaded = true
        s.loadUri(url)
    }

    /**
     * DVR reachability probe: reload the live page with cbdvr=1 so the
     * bridge content script asks the cDVR API (quota + recorded list,
     * read-only) in page context and logs statuses/counts via CBridge.
     */
    @Synchronized
    fun dvrProbe() {
        val s = session ?: return
        tuneSeq.incrementAndGet()
        mainHandler.post { cancelFallback() }
        Log.i(TAG, "DVR load livetv?tmsid=66268&cbdvr=1")
        currentTmsid = 66268L
        loaded = true
        s.loadUri("https://$SPECTRUM_HOST/livetv?tmsid=66268&cbdvr=1")
    }

    /**
     * Lineup harvest: reload the live page with cbharvest=1 so the bridge
     * content script fetches the guide channel list in page context and
     * streams it to CBridge (which writes filesDir/channels.json).
     */
    @Synchronized
    fun harvest() {
        val s = session ?: return
        tuneSeq.incrementAndGet()
        mainHandler.post { cancelFallback() }
        Log.i(TAG, "HARVEST load livetv?tmsid=66268&cbharvest=1")
        currentTmsid = 66268L
        loaded = true
        s.loadUri("https://$SPECTRUM_HOST/livetv?tmsid=66268&cbharvest=1")
    }
}
