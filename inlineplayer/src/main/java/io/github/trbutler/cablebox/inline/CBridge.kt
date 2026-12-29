package io.github.trbutler.cablebox.inline

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import java.io.File

/**
 * CB-18 bridge: a built-in WebExtension (assets/extensions/cbbridge) whose
 * content script can fetch from the signed-in Spectrum web app's own API in
 * page context and hand the response to the native side via native messaging.
 *
 * First job: the lineup harvest. When the page is loaded with cbharvest=1 the
 * content script fetches the guide channel list and streams it back in
 * chunks; we reassemble it into filesDir/channels.json.
 *
 * Two delegate registrations, because GeckoView routes them differently:
 * the runtime-level WebExtension.setMessageDelegate covers extension-page
 * (background) senders, while content-script messages are delivered to the
 * per-session delegate registered through
 * GeckoSession.webExtensionController.setMessageDelegate.
 *
 * Only sizes/counts are ever logged — never response content, cookies or
 * tokens.
 */
object CBridge {
    private const val TAG = "CBridge"
    private const val EXT_URI = "resource://android/assets/extensions/cbbridge/"
    private const val EXT_ID = "cbbridge@cablebox"
    private const val APP_NAME = "browser"

    @Volatile private var installed = false
    @Volatile private var extension: WebExtension? = null
    @Volatile private var appRef: Application? = null
    @Volatile private var activePort: WebExtension.Port? = null
    @Volatile private var activePortDelegate: WebExtension.PortDelegate? = null
    @Volatile private var activePortIsBackground: Boolean = false
    @Volatile private var liveContentProvider: String? = null
    @Volatile var onPortReady: ((provider: String) -> Unit)? = null
    @Volatile var onTuneStarted: ((seq: Int, provider: String, ref: String, ms: Long, strategy: String) -> Unit)? = null
    @Volatile var onTuneAck: ((seq: Int, provider: String, ref: String, via: String, ms: Long, width: Int, height: Int, detail: String) -> Unit)? = null
    @Volatile var onTuneFail: ((seq: Int, provider: String, ref: String, reason: String, ms: Long) -> Unit)? = null
    @Volatile var onNoContent: ((seq: Int, cmd: String, reason: String) -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val chunks = HashMap<Int, String>()
    @Volatile private var expectedTotal = -1
    private val lineupChunks = HashMap<Int, String>()
    @Volatile private var lineupTotal = -1

    fun hasLivePort(): Boolean = activePort != null

    fun hasLivePortFor(provider: String): Boolean =
        activePort != null && liveContentProvider == provider

    fun spaTune(tmsid: Long, seq: Int): Boolean =
        sendCommand(
            JSONObject()
                .put("cmd", "tune")
                .put("provider", InlineTuneContract.PROVIDER_SPECTRUM)
                .put("tmsid", tmsid)
                .put("seq", seq)
        )

    fun spaTuneYtt(yttId: String, seq: Int): Boolean =
        sendCommand(
            JSONObject()
                .put("cmd", "tune")
                .put("provider", InlineTuneContract.PROVIDER_YTT)
                .put("yttId", yttId)
                .put("seq", seq)
        )

    fun pauseVideo(): Boolean = sendCommand(JSONObject().put("cmd", "pause"))

    fun resumeVideo(): Boolean = sendCommand(JSONObject().put("cmd", "resume"))

    private fun sendCommand(cmd: JSONObject): Boolean {
        val port = activePort ?: return false
        val run = Runnable {
            try {
                port.postMessage(cmd)
            } catch (e: Exception) {
                Log.w(TAG, "postMessage failed: ${e.message}")
                if (activePort === port) activePort = null
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else mainHandler.post(run)
        return true
    }

    fun install(app: Application, runtime: GeckoRuntime) {
        appRef = app
        if (installed) return
        installed = true
        runtime.webExtensionController.ensureBuiltIn(EXT_URI, EXT_ID).accept(
            { ext ->
                if (ext == null) {
                    Log.w(TAG, "ensureBuiltIn returned null extension")
                } else {
                    extension = ext
                    ext.setMessageDelegate(delegate(), APP_NAME)
                    // A session may already exist (created before the
                    // extension finished installing): attach to it now.
                    WarmSession.session?.let { attachSession(it) }
                    Log.i(TAG, "bridge extension installed")
                }
            },
            { err -> Log.e(TAG, "ensureBuiltIn failed: ${err?.message}") }
        )
    }

    /** Register the message delegate on a session so this bridge hears the
     *  content script running in that session's pages. Safe to call before
     *  the extension is ready; the install callback re-attaches then. */
    fun attachSession(session: GeckoSession) {
        val ext = extension
        if (ext == null) {
            Log.i(TAG, "attachSession deferred (extension not ready)")
            return
        }
        session.webExtensionController.setMessageDelegate(ext, delegate(), APP_NAME)
        Log.i(TAG, "session message delegate attached")
    }

    internal fun safeOriginPath(url: String?): String {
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

    private fun delegate() = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            val envType = port.sender.environmentType
            val isBg = envType == WebExtension.MessageSender.ENV_TYPE_EXTENSION
            val envLabel = if (isBg) "bg" else "content($envType)"
            val where = safeOriginPath(port.sender.url)
            val connectedAt = SystemClock.elapsedRealtime()
            val portDelegate = object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    val json = message as? JSONObject ?: return
                    fun msgProvider(): String {
                        val raw = json.optString("provider", "")
                        return InlineTuneContract.normalizeProvider(raw)
                            ?: if (json.has("yttId")) InlineTuneContract.PROVIDER_YTT
                            else InlineTuneContract.PROVIDER_SPECTRUM
                    }
                    fun msgRef(provider: String): String =
                        if (provider == InlineTuneContract.PROVIDER_YTT) json.optString("yttId", "")
                        else json.optLong("tmsid", 0L).toString()

                    when (json.optString("type")) {
                        "bg-ready" -> {
                            Log.i(TAG, "background control port ready")
                        }
                        "ready" -> {
                            val prov = msgProvider()
                            liveContentProvider = prov
                            Log.i(TAG, "content script ready provider=$prov (${json.optString("path")})")
                            onPortReady?.invoke(prov)
                        }
                        "content-disconnected" -> {
                            val prov = InlineTuneContract.normalizeProvider(json.optString("provider", ""))
                            if (prov == null || liveContentProvider == prov) {
                                liveContentProvider = null
                            }
                        }
                        "tune-started" -> {
                            val prov = msgProvider()
                            val seq = json.optInt("seq", -1)
                            val ref = msgRef(prov)
                            val ms = json.optLong("ms", 0L)
                            val strategy = json.optString("strategy", "")
                            onTuneStarted?.invoke(seq, prov, ref, ms, strategy)
                        }
                        "tune-ack" -> {
                            val prov = msgProvider()
                            val seq = json.optInt("seq", -1)
                            val ref = msgRef(prov)
                            val via = json.optString("via", "spa")
                            val ms = json.optLong("ms", 0L)
                            val width = json.optInt("w", 0)
                            val height = json.optInt("h", 0)
                            val detail = json.optString("detail", "")
                            onTuneAck?.invoke(seq, prov, ref, via, ms, width, height, detail)
                        }
                        "tune-fail" -> {
                            val prov = msgProvider()
                            val seq = json.optInt("seq", -1)
                            val ref = msgRef(prov)
                            val reason = json.optString("reason", "unknown")
                            val ms = json.optLong("ms", 0L)
                            onTuneFail?.invoke(seq, prov, ref, reason, ms)
                        }
                        "no-content" -> {
                            val seq = json.optInt("seq", -1)
                            val cmd = json.optString("cmd", "")
                            val reason = json.optString("reason", "unknown")
                            Log.i(TAG, "no live content script for cmd=$cmd seq=$seq reason=$reason")
                            onNoContent?.invoke(seq, cmd, reason)
                        }
                        "paused", "resumed" -> {
                            Log.i(TAG, "video ${json.optString("type")} provider=${msgProvider()} (elements=${json.optInt("count", 0)})")
                        }
                        "log" -> Log.i(TAG, "page: ${json.optString("msg").take(300)}")
                    }
                }

                override fun onDisconnect(port: WebExtension.Port) {
                    val aliveMs = SystemClock.elapsedRealtime() - connectedAt
                    if (activePort === port) {
                        activePort = null
                        activePortDelegate = null
                        activePortIsBackground = false
                        liveContentProvider = null
                    }
                    Log.i(TAG, "control port disconnected env=$envLabel aliveMs=$aliveMs url=$where")
                }
            }
            // Prefer the persistent background port over any transient content port.
            if (isBg || !activePortIsBackground || activePort == null) {
                activePort = port
                activePortDelegate = portDelegate
                activePortIsBackground = isBg
            }
            port.setDelegate(portDelegate)
            Log.i(TAG, "control port connected env=$envLabel url=$where")
        }

        override fun onMessage(
            nativeApp: String,
            message: Any,
            sender: WebExtension.MessageSender
        ): GeckoResult<Any>? {
            try {
                val json = message as? JSONObject
                if (json == null) {
                    Log.w(TAG, "ignoring non-JSON message (${message.javaClass.simpleName})")
                    return null
                }
                when (json.optString("type")) {
                    "log" -> Log.i(TAG, "page: ${json.optString("msg").take(300)}")
                    "error" -> Log.e(TAG, "page error: ${json.optString("msg").take(500)}")
                    "channels" -> {
                        val idx = json.optInt("chunk", -1)
                        val total = json.optInt("total", -1)
                        val data = json.optString("data")
                        if (idx >= 0 && total > 0) {
                            synchronized(chunks) {
                                if (idx == 0) {
                                    chunks.clear()
                                    expectedTotal = total
                                }
                                chunks[idx] = data
                            }
                            Log.i(TAG, "chunk $idx of $total (${data.length} chars)")
                        }
                    }
                    "channels-done" -> {
                        val text: String
                        synchronized(chunks) {
                            val sb = StringBuilder()
                            for (i in 0 until expectedTotal) sb.append(chunks[i] ?: "")
                            text = sb.toString()
                        }
                        writeFile("channels.json", text)
                    }
                    "lineup" -> {
                        val idx = json.optInt("chunk", -1)
                        val total = json.optInt("total", -1)
                        val data = json.optString("data")
                        if (idx >= 0 && total > 0) {
                            synchronized(lineupChunks) {
                                if (idx == 0) {
                                    lineupChunks.clear()
                                    lineupTotal = total
                                }
                                lineupChunks[idx] = data
                            }
                            Log.i(TAG, "lineup chunk $idx of $total (${data.length} chars)")
                        }
                    }
                    "lineup-done" -> {
                        val text: String
                        synchronized(lineupChunks) {
                            val sb = StringBuilder()
                            for (i in 0 until lineupTotal) sb.append(lineupChunks[i] ?: "")
                            text = sb.toString()
                        }
                        writeFile("lineup.json", text)
                    }
                    else -> Log.w(TAG, "unknown message type: ${json.optString("type")}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "onMessage failed: ${e.message}")
            }
            return null
        }
    }

    private fun writeFile(name: String, text: String) {
        val app = appRef
        if (app == null) {
            Log.e(TAG, "$name done but no app ref; ${text.length} chars dropped")
        } else {
            val f = File(app.filesDir, name)
            f.writeText(text)
            Log.i(TAG, "$name written: ${text.length} chars")
        }
    }
}
