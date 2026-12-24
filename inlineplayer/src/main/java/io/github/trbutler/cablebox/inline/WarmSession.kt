package io.github.trbutler.cablebox.inline

import android.app.Application
import android.util.Log
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings

/**
 * CB-18 warm session: one GeckoRuntime + one GeckoSession for watch.spectrum.net,
 * created by WarmService and kept alive for the life of the process. The player
 * activity borrows the session; it never closes it. Tuning a new channel is a
 * loadUri on an already-booted Spectrum web app instead of a cold start.
 */
object WarmSession {
    private const val TAG = "InlinePlayer"
    const val SPECTRUM_HOST = "watch.spectrum.net"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"

    @Volatile private var runtime: GeckoRuntime? = null
    @Volatile var session: GeckoSession? = null
        private set
    @Volatile var currentTmsid: Long = 0L
        private set
    @Volatile var loaded: Boolean = false
        private set

    fun runtime(app: Application): GeckoRuntime =
        runtime ?: synchronized(this) {
            runtime ?: GeckoRuntime.create(
                app,
                GeckoRuntimeSettings.Builder()
                    .javaScriptEnabled(true)
                    .consoleOutput(true) // page console -> logcat (GeckoConsole); the bridge script logs its progress there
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
        s.open(runtime(app))
        session = s
        CBridge.attachSession(s)
        if (startTmsid > 0) tune(startTmsid)
        return s
    }

    @Synchronized
    fun tune(tmsid: Long) {
        val s = session ?: return
        if (tmsid == currentTmsid && loaded) {
            Log.i(TAG, "TUNE skip (already on $tmsid)")
            return
        }
        val url = "https://$SPECTRUM_HOST/livetv?tmsid=$tmsid"
        Log.i(TAG, "TUNE $url")
        currentTmsid = tmsid
        loaded = true
        s.loadUri(url)
    }

    /**
     * Lineup harvest: reload the live page with cbharvest=1 so the bridge
     * content script fetches the guide channel list in page context and
     * streams it to CBridge (which writes filesDir/channels.json).
     */
    /**
     * DVR reachability probe: reload the live page with cbdvr=1 so the
     * bridge content script asks the cDVR API (quota + recorded list,
     * read-only) in page context and logs statuses/counts via CBridge.
     */
    @Synchronized
    fun dvrProbe() {
        val s = session ?: return
        Log.i(TAG, "DVR load livetv?tmsid=66268&cbdvr=1")
        currentTmsid = 66268L
        loaded = true
        s.loadUri("https://$SPECTRUM_HOST/livetv?tmsid=66268&cbdvr=1")
    }

    @Synchronized
    fun harvest() {
        val s = session ?: return
        Log.i(TAG, "HARVEST load livetv?tmsid=66268&cbharvest=1")
        currentTmsid = 66268L
        loaded = true
        s.loadUri("https://$SPECTRUM_HOST/livetv?tmsid=66268&cbharvest=1")
    }
}
