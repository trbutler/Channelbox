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
    const val YOUTUBE_TV_HOST = "tv.youtube.com"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"
    private const val SPA_START_FALLBACK_MS = 750L
    private const val SPA_PLAY_FALLBACK_MS = 6_500L
    private const val YTT_SPA_PLAY_FALLBACK_MS = 8_000L
    private const val PREWARM_PAUSE_DELAY_MS = 3_000L

    @Volatile private var runtime: GeckoRuntime? = null
    @Volatile var session: GeckoSession? = null
        private set
    @Volatile var currentKey: InlineTuneContract.TuneKey? = null
        private set
    @Volatile var currentTmsid: Long = 0L
        private set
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
        CBridge.onTuneStarted = { seq, provider, ref, ms, strategy ->
            mainHandler.post {
                val fb = pendingFallback
                if (seq == tuneSeq.get() && ackedSeq.get() != seq && fb != null) {
                    mainHandler.removeCallbacks(fb)
                    val stage2Ms = if (provider == InlineTuneContract.PROVIDER_YTT) {
                        YTT_SPA_PLAY_FALLBACK_MS
                    } else {
                        SPA_PLAY_FALLBACK_MS
                    }
                    mainHandler.postDelayed(fb, stage2Ms)
                    val strat = if (strategy.isNotEmpty()) " strat=$strategy" else ""
                    val label = if (provider == InlineTuneContract.PROVIDER_YTT) "yttId=$ref" else "tmsid=$ref"
                    Log.i(TAG, "TUNE ${provider}-spa-started $label$strat in ${ms}ms (seq=$seq)")
                }
            }
        }
        CBridge.onTuneAck = { seq, provider, ref, via, ms, width, height, detail ->
            mainHandler.post {
                if (seq == tuneSeq.get()) {
                    ackedSeq.set(seq)
                    cancelFallback()
                    val dim = if (width > 0 && height > 0) " ${width}x${height}" else ""
                    val info = if (detail.isNotEmpty()) " ($detail)" else ""
                    val label = if (provider == InlineTuneContract.PROVIDER_YTT) "yttId=$ref" else "tmsid=$ref"
                    Log.i(TAG, "TUNE ${provider}-spa-ok $label via=$via$dim in ${ms}ms$info")
                    if (!activityVisible) pauseVideoIfBackground()
                }
            }
        }
        CBridge.onTuneFail = { seq, provider, ref, reason, ms ->
            mainHandler.post {
                val fb = pendingFallback
                if (seq == tuneSeq.get() && ackedSeq.get() != seq && fb != null) {
                    val label = if (provider == InlineTuneContract.PROVIDER_YTT) "yttId=$ref" else "tmsid=$ref"
                    Log.i(TAG, "TUNE ${provider}-spa-fail $label reason=$reason in ${ms}ms -> loadUri (seq=$seq)")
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
        CBridge.onPortReady = { _ ->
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
    fun ensure(app: Application, startTmsid: Long): GeckoSession =
        ensure(app, InlineTuneContract.spectrumKey(startTmsid))

    @Synchronized
    fun ensure(app: Application, startKey: InlineTuneContract.TuneKey?): GeckoSession {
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
        if (startKey != null) tune(startKey)
        return s
    }

    @Synchronized
    fun tune(tmsid: Long) {
        val key = InlineTuneContract.spectrumKey(tmsid) ?: return
        tune(key)
    }

    @Synchronized
    fun tune(provider: String, ref: String) {
        val p = InlineTuneContract.normalizeProvider(provider) ?: return
        tune(InlineTuneContract.TuneKey(p, ref.trim()))
    }

    /**
     * A2277: Provider-aware tune entrypoint. Keys "already on this channel"
     * on (provider, ref) so Spectrum tmsids and YouTube TV watch IDs never
     * collide across namespaces, and only attempts Spectrum SPA switches when
     * the session is already on watch.spectrum.net.
     */
    @Synchronized
    fun tune(key: InlineTuneContract.TuneKey) {
        val s = session ?: return
        val url = key.watchUrl() ?: run {
            Log.w(TAG, "TUNE ignored invalid target provider=${key.provider}")
            return
        }
        if (key == currentKey && loaded) {
            Log.i(TAG, "TUNE skip (already on ${key.provider}:${key.ref})")
            if (activityVisible) mainHandler.post { resumeVideoIfPaused() }
            return
        }
        val prevProvider = currentKey?.provider
        val seq = tuneSeq.incrementAndGet()
        pausedInBackground = false
        mainHandler.post { cancelFallback() }

        when (key.provider) {
            InlineTuneContract.PROVIDER_SPECTRUM -> {
                val tmsid = key.tmsidOrZero()
                if (tmsid <= 0L) return
                if (loaded && prevProvider != InlineTuneContract.PROVIDER_YTT &&
                    CBridge.hasLivePortFor(InlineTuneContract.PROVIDER_SPECTRUM) &&
                    CBridge.spaTune(tmsid, seq)
                ) {
                    Log.i(TAG, "TUNE spa-try $url (seq=$seq)")
                    currentKey = key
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
                            mainHandler.postDelayed(fallback, SPA_START_FALLBACK_MS)
                        }
                    }
                    return
                }
                Log.i(TAG, "TUNE $url")
                currentKey = key
                currentTmsid = tmsid
                loaded = true
                s.loadUri(url)
            }
            InlineTuneContract.PROVIDER_YTT -> {
                if (loaded && prevProvider != InlineTuneContract.PROVIDER_SPECTRUM &&
                    CBridge.hasLivePortFor(InlineTuneContract.PROVIDER_YTT) &&
                    CBridge.spaTuneYtt(key.ref, seq)
                ) {
                    Log.i(TAG, "TUNE ytt-spa-try ${CBridge.safeOriginPath(url)} (seq=$seq)")
                    currentKey = key
                    currentTmsid = 0L
                    val fallback = Runnable {
                        if (tuneSeq.get() == seq && ackedSeq.get() != seq) {
                            pendingFallback = null
                            Log.i(TAG, "TUNE ytt-spa-fallback->loadUri ${CBridge.safeOriginPath(url)} (seq=$seq)")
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
                Log.i(TAG, "TUNE ytt ${key.ref} -> ${CBridge.safeOriginPath(url)}")
                currentKey = key
                currentTmsid = 0L
                loaded = true
                s.loadUri(url)
            }
        }
    }

    /**
     * A2277: load an arbitrary URL in the warm session (YouTube TV sign-in /
     * playback). Reached via the activity's EXTRA_URL route; Spectrum and YTT
     * guide tunes go through tune(key). Resets the tune bookkeeping so the next
     * channel tune is never mistaken for "already on this channel".
     */
    @Synchronized
    fun loadUrl(url: String) {
        val s = session ?: return
        tuneSeq.incrementAndGet()
        mainHandler.post { cancelFallback() }
        Log.i(TAG, "LOAD " + CBridge.safeOriginPath(url))
        currentKey = null
        currentTmsid = 0L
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
        currentKey = InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_SPECTRUM, "66268")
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
        currentKey = InlineTuneContract.TuneKey(InlineTuneContract.PROVIDER_SPECTRUM, "66268")
        currentTmsid = 66268L
        loaded = true
        s.loadUri("https://$SPECTRUM_HOST/livetv?tmsid=66268&cbharvest=1")
    }
}
