package io.github.axon07.channelbox.system

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.axon07.channelbox.MainActivity
import io.github.axon07.channelbox.container
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * CB-13: the resident control service — the production pipe for the web remote, so it
 * never needs a debug-bridge tunnel to the box. A small HTTP server on the home
 * network in the PhoneLink shape (site-local callers only, hand-rolled parsing,
 * work handed to the app on the main thread), with a paired bearer token.
 *
 * The token is generated on first run and kept in the settings store. It is handed
 * out exactly once, over loopback only, at GET /pair (the pairing step — the remote
 * fetches it through a local channel and saves it); after that the endpoint stays
 * shut. The token is never logged.
 *
 * Routes (all but /pair and the fireplace need the bearer token):
 *   GET  /pair            loopback, once: the pairing token
 *   GET  /v1/state        what the app knows: foreground, current channel
 *   POST /v1/tune         {"number": 26} — tunes through the app's own remote path
 *   POST /v1/key          {"key": "channelup"} — surfer keys (see MainActivity)
 *   POST /v1/guide        bring the guide up
 *   GET  /fireplace.m3u8  loopback only: the fireplace, served from on-box media
 *   GET  /fireplace/<seg> loopback only
 */
object ControlService {
    const val PORT = 8713
    private const val TAG = "ControlService"

    /** Implemented by MainActivity; commands arrive off the main thread. */
    interface Handler {
        fun stateJson(): String
        fun tune(number: Int)
        fun guide()

        /** Returns null when the key was delivered, else a plain reason it wasn't. */
        fun key(key: String): String?
    }

    @Volatile
    var handler: Handler? = null

    private var server: ServerSocket? = null
    private val main = Handler(Looper.getMainLooper())
    private val pairLock = Any()

    @Volatile
    private var token: String? = null

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), PORT), 50)
            }
        } catch (e: Exception) {
            Log.w(TAG, "failed to bind control service on port $PORT: ${e.message}")
            return
        }
        server = ss
        val app = context.applicationContext
        thread(name = "cb13-control", isDaemon = true) {
            while (!ss.isClosed) {
                val socket = try {
                    ss.accept()
                } catch (e: Exception) {
                    // A client vanishing mid-handshake can make accept() throw;
                    // that must never kill the only listener. Keep serving
                    // unless the socket itself is gone.
                    if (ss.isClosed) break
                    Thread.sleep(50)
                    continue
                }
                thread(isDaemon = true) {
                    runCatching { handle(app, socket) }
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun token(context: Context): String {
        token?.let { return it }
        val made = runBlocking { context.container.settings.controlToken() }
        token = made
        return made
    }

    private fun authorized(context: Context, headers: Map<String, String>): Boolean {
        val given = headers["authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
        if (given.isEmpty()) return false
        val want = token(context)
        return MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), want.toByteArray(Charsets.UTF_8))
    }

    private fun handle(context: Context, socket: Socket) {
        socket.soTimeout = 10_000
        val from = socket.inetAddress
        if (!(from.isSiteLocalAddress || from.isLoopbackAddress || from.isLinkLocalAddress)) return
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        // Some player stacks send the absolute URI form
        // (http://127.0.0.1:8713/fireplace.m3u8) instead of the origin form
        // (/fireplace.m3u8); normalise before routing or the fireplace
        // route misses and the request falls through to the auth check.
        val target = parts[1]
        val originForm = if (target.startsWith("http://") || target.startsWith("https://")) {
            val rest = target.substringAfter("://").substringAfter('/', "")
            if (rest.isEmpty()) "/" else "/$rest"
        } else {
            target
        }
        val path = originForm.substringBefore('?')
        val headers = mutableMapOf<String, String>()
        var length = 0
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) {
                val name = line.substring(0, i).trim().lowercase()
                val value = line.substring(i + 1).trim()
                headers[name] = value
                if (name == "content-length") length = value.toIntOrNull() ?: 0
            }
        }
        val out = socket.getOutputStream()
        fun respond(status: String, body: String, type: String = "application/json") {
            val bytes = body.toByteArray(Charsets.UTF_8)
            out.write(
                ("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()
            )
            out.write(bytes)
            out.flush()
        }
        fun bodyText(): String {
            if (length !in 1..65_536) return ""
            val buf = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(buf, read, length - read)
                if (n < 0) break
                read += n
            }
            return String(buf, 0, read, Charsets.UTF_8)
        }

        // The fireplace lives on the box and is only ever fetched by the box's own
        // player, so it is loopback-only and needs no token (the player can't send one).
        // The playlist is served at /fireplace.m3u8, so the player resolves
        // its relative segment names against the root (/fireplace-s000.ts);
        // accept those here too, not just /fireplace/<seg>.
        if ((method == "GET" || method == "HEAD") && (path == "/fireplace.m3u8" || path.startsWith("/fireplace/") ||
                SEGMENT.matches(path.removePrefix("/")))
        ) {
            if (!from.isLoopbackAddress) {
                respond("403 Forbidden", """{"ok":false,"error":"fireplace is local to the box"}""")
                return
            }
            serveFireplace(context, path, out, headOnly = method == "HEAD")
            return
        }

        if (method == "GET" && path == "/pair") {
            if (!from.isLoopbackAddress) {
                respond("403 Forbidden", """{"ok":false,"error":"pairing is local to the box"}""")
                return
            }
            val pairReply = synchronized(pairLock) {
                val claimed = runBlocking { context.container.settings.controlTokenClaimed() }
                if (claimed) {
                    null
                } else {
                    val t = token(context)
                    runBlocking { context.container.settings.claimControlToken() }
                    JSONObject().put("ok", true).put("token", t).put("port", PORT).toString()
                }
            }
            if (pairReply == null) {
                respond("403 Forbidden", """{"ok":false,"error":"already paired"}""")
            } else {
                respond("200 OK", pairReply)
            }
            return
        }

        if (!authorized(context, headers)) {
            respond("401 Unauthorized", """{"ok":false,"error":"bad or missing token"}""")
            return
        }
        val h = handler
        when {
            method == "GET" && path == "/v1/state" -> {
                if (h == null) respond("503 Service Unavailable", """{"ok":false,"error":"app not ready"}""")
                else respond("200 OK", h.stateJson())
            }
            method == "POST" && path == "/v1/tune" -> {
                val n = runCatching { JSONObject(bodyText()).optInt("number", -1) }.getOrDefault(-1)
                if (n < 0) respond("400 Bad Request", """{"ok":false,"error":"no channel number"}""")
                else {
                    main.post {
                        if (h != null) h.tune(n)
                        else launchMainRemote(context, RemoteAccessibilityService.CMD_NUMBER, n)
                    }
                    respond("200 OK", """{"ok":true,"accepted":true,"number":$n}""")
                }
            }
            method == "POST" && path == "/v1/key" -> {
                val k = runCatching { JSONObject(bodyText()).optString("key", "") }.getOrDefault("")
                if (h == null) respond("503 Service Unavailable", """{"ok":false,"error":"app not ready"}""")
                else if (k.isEmpty()) respond("400 Bad Request", """{"ok":false,"error":"no key"}""")
                else {
                    val err = h.key(k)
                    if (err == null) respond("200 OK", """{"ok":true}""")
                    else respond("400 Bad Request", JSONObject().put("ok", false).put("error", err).toString())
                }
            }
            method == "POST" && path == "/v1/guide" -> {
                main.post {
                    if (h != null) h.guide()
                    else launchMainRemote(context, RemoteAccessibilityService.CMD_GUIDE, 0)
                }
                respond("200 OK", """{"ok":true}""")
            }
            else -> respond("404 Not Found", """{"ok":false,"error":"no such route"}""")
        }
    }

    private fun launchMainRemote(context: Context, command: String, value: Int) {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(RemoteAccessibilityService.ACTION_REMOTE)
            .putExtra(RemoteAccessibilityService.EXTRA_COMMAND, command)
            .putExtra(RemoteAccessibilityService.EXTRA_VALUE, value)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { context.startActivity(intent) }
    }

    private val SEGMENT = Regex("""fireplace(-s\d{3,5})?\.(m3u8|ts)""")

    private fun serveFireplace(context: Context, path: String, out: java.io.OutputStream, headOnly: Boolean = false) {
        fun respond(status: String, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            out.write(
                ("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()
            )
            if (!headOnly) out.write(bytes)
            out.flush()
        }
        val name = path.substringAfterLast('/')
        if (!SEGMENT.matches(name)) {
            respond("404 Not Found", """{"ok":false,"error":"no such fireplace file"}""")
            return
        }
        val dir = File(context.getExternalFilesDir(null), "fireplace")
        val file = File(dir, name)
        if (!file.isFile) {
            respond("404 Not Found", """{"ok":false,"error":"fireplace media not on the box yet"}""")
            return
        }
        val type = if (name.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t"
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${file.length()}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()
        )
        if (!headOnly) {
            FileInputStream(file).use { src ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8").trimEnd('\r')
            buf.write(b)
            if (buf.size() > 8_192) return null
        }
    }
}
