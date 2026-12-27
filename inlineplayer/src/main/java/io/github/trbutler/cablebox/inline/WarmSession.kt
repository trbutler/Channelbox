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
 * CB-18 warm session: one GeckoRuntime + one GeckoSession for the provider's web player,
 * created by WarmService and kept alive for the life of the process. The player
 * activity borrows the session; it never closes it.
 *
 * On Spectrum, when the page's CBridge control port is live, channel hops try an in-page SPA
 * route change first (with a bounded loadUri fallback so playback never stalls).
 * While the player activity is in the background, `<video>` is paused via CBridge
 * so the SPA stays hot in RAM without decoding HD DRM video behind the guide.
 * YouTube TV channel hops load the watch page (no in-page switch yet).
 */
object WarmSession {
    private const val TAG = "InlinePlayer"
    private const val SPECTRUM_HOST = "watch.spectrum.net"
    private const val YOUTUBE_TV_HOST = "tv.youtube.com"
    private const val GOOGLE_SIGN_IN_HOST = "accounts.google.com"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"
    private const val SPA_START_FALLBACK_MS = 750L
    private const val SPA_PLAY_FALLBACK_MS = 6_500L
    private const val PREWARM_PAUSE_DELAY_MS = 3_000L

    @Volatile private var runtime: GeckoRuntime? = null
    @Volatile var session: GeckoSession? = null
        private set
    @Volatile private var currentUrl: String? = null
    /** Where the page really is, which is not [currentUrl] after a redirect (sign-in). */
    @Volatile private var location: String? = null
    @Volatile var loaded: Boolean = false
        private set
    @Volatile private var activityVisible: Boolean = false
    @Volatile private var pausedInBackground: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tuneSeq = AtomicInteger(0)
    private val ackedSeq = AtomicInteger(0)
    private var pendingFallback: Runnable? = null
    private var pendingPrewarmPause: Runnable? = null

    init {
        CBridge.onTuneStarted = { seq, tmsid, ms ->
            mainHandler.post {
                val fb = pendingFallback
                if (seq == tuneSeq.get() && ackedSeq.get() != seq && fb != null) {
                    mainHandler.removeCallbacks(fb)
                    mainHandler.postDelayed(fb, SPA_PLAY_FALLBACK_MS)
                    Log.i(TAG, "TUNE spa-started tmsid=$tmsid in ${ms}ms (seq=$seq)")
                }
            }
        }
        CBridge.onTuneAck = { seq, tmsid, via, ms, width, height, detail ->
            mainHandler.post {
                if (seq == tuneSeq.get()) {
                    ackedSeq.set(seq)
                    cancelFallback()
                    val dim = if (width > 0 && height > 0) " ${width}x${height}" else ""
                    val info = if (detail.isNotEmpty()) " ($detail)" else ""
                    Log.i(TAG, "TUNE spa-ok tmsid=$tmsid via=$via$dim in ${ms}ms$info")
                    if (!activityVisible) pauseVideoIfBackground()
                }
            }
        }
        CBridge.onTuneFail = { seq, tmsid, reason, ms ->
            mainHandler.post {
                val fb = pendingFallback
                if (seq == tuneSeq.get() && ackedSeq.get() != seq && fb != null) {
                    Log.i(TAG, "TUNE spa-fail tmsid=$tmsid reason=$reason in ${ms}ms -> loadUri (seq=$seq)")
                    cancelFallback()
                    fb.run()
                }
            }
        }
        CBridge.onNoContent = { seq, cmd, reason ->
            if (cmd == "tune") {
                mainHandler.post {
                    val fb = pendingFallback
                    if (seq == tuneSeq.get() && fb != null) {
                        Log.i(TAG, "TUNE spa-fast-fallback reason=$reason (seq=$seq)")
                        cancelFallback()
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
                    resumeVideoIfPaused()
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

    private fun pauseVideoIfBackground() {
        if (!activityVisible && !pausedInBackground && CBridge.pauseVideo()) {
            pausedInBackground = true
        }
    }

    private fun resumeVideoIfPaused() {
        if (pausedInBackground) {
            pausedInBackground = false
            CBridge.resumeVideo()
        }
    }

    private fun scheduleBackgroundPause(delayMs: Long) {
        cancelBackgroundPause()
        val task = Runnable {
            pendingPrewarmPause = null
            pauseVideoIfBackground()
        }
        pendingPrewarmPause = task
        mainHandler.postDelayed(task, delayMs)
    }

    fun onActivityVisible(visible: Boolean) {
        activityVisible = visible
        mainHandler.post {
            if (visible) {
                cancelBackgroundPause()
                resumeVideoIfPaused()
            } else {
                // Keep the GeckoSession + Spectrum SPA warm, just stop decoding video.
                pauseVideoIfBackground()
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
    fun ensure(app: Application, startUrl: String?): GeckoSession {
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
                val grant = (host == SPECTRUM_HOST || host == YOUTUBE_TV_HOST) && perm.permission in intArrayOf(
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
                location = url
                Log.i(TAG, "NAV loc=${CBridge.safeOriginPath(url)} gesture=$hasUserGesture")
            }
        }
        s.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                Log.i(TAG, "NAV start ${CBridge.safeOriginPath(url)}")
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
        tune(startUrl ?: "https://$SPECTRUM_HOST/livetv?tmsid=66268")
        return s
    }

    /**
     * True when YouTube TV has sent us to a sign-in or welcome page instead of the channel.
     * Spectrum keeps the harness keys as before.
     */
    fun signingIn(): Boolean {
        val u = android.net.Uri.parse(location ?: return false)
        return u.host == GOOGLE_SIGN_IN_HOST ||
            (u.host == YOUTUBE_TV_HOST && u.path?.startsWith("/watch") != true)
    }

    @Synchronized
    fun tune(url: String) {
        val s = session ?: return
        if (url == currentUrl && loaded && !signingIn()) {
            Log.i(TAG, "TUNE skip (already on $url)")
            if (activityVisible) mainHandler.post { resumeVideoIfPaused() }
            return
        }
        // Only a Spectrum page can switch to a Spectrum channel in place.
        val target = android.net.Uri.parse(url)
        val tmsid = if (target.host == SPECTRUM_HOST &&
            android.net.Uri.parse(location ?: "").host == SPECTRUM_HOST
        ) target.getQueryParameter("tmsid")?.toLongOrNull() else null
        val seq = tuneSeq.incrementAndGet()
        pausedInBackground = false
        mainHandler.post { cancelFallback() }
        if (loaded && tmsid != null && CBridge.hasLivePort() && CBridge.spaTune(tmsid, seq)) {
            Log.i(TAG, "TUNE spa-try $url (seq=$seq)")
            currentUrl = url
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
                    mainHandler.postDelayed(fallback, SPA_START_FALLBACK_MS)
                }
            }
            return
        }
        Log.i(TAG, "TUNE $url")
        currentUrl = url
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
        currentUrl = "https://$SPECTRUM_HOST/livetv?tmsid=66268"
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
        currentUrl = "https://$SPECTRUM_HOST/livetv?tmsid=66268"
        loaded = true
        s.loadUri("https://$SPECTRUM_HOST/livetv?tmsid=66268&cbharvest=1")
    }
}
