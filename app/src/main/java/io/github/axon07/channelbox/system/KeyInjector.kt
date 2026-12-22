package io.github.axon07.channelbox.system

import android.content.Context
import android.view.KeyEvent
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * Cablebox CB-13: sends key events (digits, CH±) into other apps — Spectrum above all —
 * which Android normally forbids (INJECT_EVENTS is signature-only).
 *
 * The route is the box's own ADB daemon: Cablebox keeps an RSA key in its private
 * storage, connects to adbd on 127.0.0.1:5555 (libadb-android), and runs
 * `input keyevent …` shell commands. The first connect makes adbd show its
 * "Allow USB debugging?" dialog on the TV; Tim taps Allow once (with "always allow")
 * and the key is trusted from then on. See docs/CB13-KEY-INJECTOR.md for the
 * tradeoffs (network ADB stays enabled on the LAN) and the re-enable steps.
 *
 * One injector for every caller: the guide (TvViewModel.tuneExternal), the remote
 * handler (its number routing ends in tuneExternal too) and the CB-14 overlay.
 */
class KeyInjector private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val manager = CableboxAdbManager(appContext)

    @Volatile
    var lastError: String? = null
        private set

    /** True when an authorized ADB connection to this box is up. */
    fun isConnected(): Boolean = manager.isConnected

    /**
     * Connects to the box's adbd, generating the app's key on first use.
     * The first-ever connect needs Tim to accept adbd's on-screen authorization
     * dialog; until he does, this returns false and [lastError] says why.
     */
    suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        if (manager.isConnected) return@withContext true
        try {
            manager.connect(HOST, PORT)
            Log.d(TAG, "connect returned, isConnected=" + manager.isConnected)
            lastError = if (manager.isConnected) null else "ADB connection refused"
            manager.isConnected
        } catch (e: Exception) {
            Log.w(TAG, "connect failed", e)
            lastError = e.message ?: e.javaClass.simpleName
            false
        }
    }

    /** Sends one key event, connecting first if needed. */
    suspend fun sendKey(keycode: Int): Boolean = shell(shellCommand(listOf(keycode)))

    /** Sends keys back to back in a single shell invocation — Spectrum mis-tunes on slow digits. */
    suspend fun sendKeys(keycodes: List<Int>): Boolean = shell(shellCommand(keycodes))

    /** Tunes [channel] in the foreground provider app by typing its digits rapidly. */
    suspend fun tune(channel: Int): Boolean = sendKeys(digitKeycodes(channel))

    /**
     * Health check for Settings: ADB reachable and authorized. A refused or
     * unauthorized connect means network debugging is off (reset/OTA) or the
     * one-time authorization hasn't been accepted yet — the UI shows
     * "tuning needs setup" rather than failing silently at tune time.
     */
    suspend fun healthCheck(): Boolean = connect()

    private suspend fun shell(command: String): Boolean {
        if (!connect()) return false
        return withContext(Dispatchers.IO) {
            try {
                val stream: AdbStream = manager.openStream(command)
                // Drain until the shell exits so the command actually completes.
                stream.openInputStream().use { input ->
                    val buf = ByteArray(1024)
                    while (input.read(buf) != -1) { /* discard */ }
                }
                stream.close()
                true
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                false
            }
        }
    }

    /** The ADB connection, with Cablebox's own key pair persisted in private storage. */
    private class CableboxAdbManager(private val context: Context) : AbsAdbConnectionManager() {
        init {
            // throwOnUnauthorised stays false: on first contact adbd rejects the
            // signature, we answer with our public key, and adbd shows its Allow
            // dialog on the TV. The connect call waits for Tim to accept it, so
            // give it a bounded two minutes rather than forever.
            setTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        }

        private val keyFile = File(context.filesDir, "adb_key.pkcs8")
        private val certFile = File(context.filesDir, "adb_cert.der")
        private var keyPair: Pair<PrivateKey, Certificate>? = null

        @Synchronized
        private fun loadOrCreate(): Pair<PrivateKey, Certificate> {
            keyPair?.let { return it }
            val loaded = runCatching {
                val key = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(certFile.inputStream())
                key to cert
            }.getOrNull()
            if (loaded != null) {
                keyPair = loaded
                return loaded
            }
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048)
            val keys = generator.generateKeyPair()
            val now = System.currentTimeMillis()
            val cert = JcaX509CertificateConverter().getCertificate(
                JcaX509v3CertificateBuilder(
                    X500Name("CN=Cablebox"),
                    BigInteger.valueOf(now),
                    Date(now),
                    Date(now + 20L * 365 * 24 * 3600 * 1000),
                    X500Name("CN=Cablebox"),
                    keys.public,
                ).build(JcaContentSignerBuilder("SHA256withRSA").build(keys.private))
            )
            keyFile.writeBytes(keys.private.encoded)
            certFile.writeBytes(cert.encoded)
            val created = keys.private to cert
            keyPair = created
            return created
        }

        override fun getPrivateKey(): PrivateKey = loadOrCreate().first
        override fun getCertificate(): Certificate = loadOrCreate().second
        override fun getDeviceName(): String = "Cablebox"
    }

    companion object {
        private const val TAG = "KeyInjector"
        const val HOST = "127.0.0.1"
        const val PORT = 5555

        @Volatile
        private var instance: KeyInjector? = null

        fun get(context: Context): KeyInjector = instance ?: synchronized(this) {
            instance ?: KeyInjector(context).also { instance = it }
        }

        /** Keycodes for a channel number's digits, e.g. 26 -> [KEYCODE_2, KEYCODE_6]. */
        fun digitKeycodes(channel: Int): List<Int> =
            channel.toString().map { KeyEvent.KEYCODE_0 + (it - '0') }

        /** One shell destination typing every key back to back, no Enter (Spectrum auto-tunes). */
        fun shellCommand(keycodes: List<Int>): String =
            keycodes.joinToString(separator = ";input keyevent ", prefix = "shell:input keyevent ")
    }
}
