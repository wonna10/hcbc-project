package com.hcbc.greyout

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import android.util.Log
import android.widget.Toast
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * The app's own adb client. It talks to the phone's adb daemon over Wireless debugging, the
 * way a computer would, so a tester can do the one-time setup with no computer.
 * The key pair identifies GreyOut to the phone and is kept in the app's private files.
 */
private class AdbConnection(context: Context) : AbsAdbConnectionManager() {
    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val keyFile = File(context.filesDir, "adb_private.key")
        val certFile = File(context.filesDir, "adb_cert.der")
        var loadedKey: PrivateKey? = null
        var loadedCert: Certificate? = null
        if (keyFile.exists() && certFile.exists()) {
            runCatching {
                loadedKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                loadedCert = certFile.inputStream().use {
                    CertificateFactory.getInstance("X.509").generateCertificate(it)
                }
            }
        }
        if (loadedKey == null || loadedCert == null) {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val algorithm = "SHA512withRSA"
            val name = X500Name("CN=GreyOut")
            val notBefore = Date()
            val notAfter = Date(System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000)
            val extensions = CertificateExtensions().apply {
                set("SubjectKeyIdentifier",
                    SubjectKeyIdentifierExtension(KeyIdentifier(pair.public).identifier))
            }
            val info = X509CertInfo().apply {
                set("version", CertificateVersion(2))
                set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
                set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(algorithm)))
                set("subject", CertificateSubjectName(name))
                set("key", CertificateX509Key(pair.public))
                set("validity", CertificateValidity(notBefore, notAfter))
                set("issuer", CertificateIssuerName(name))
                set("extensions", extensions)
            }
            val signed = X509CertImpl(info).apply { sign(pair.private, algorithm) }
            keyFile.writeBytes(pair.private.encoded)
            certFile.writeBytes(signed.encoded)
            loadedKey = pair.private
            loadedCert = signed
        }
        key = loadedKey!!
        cert = loadedCert!!
    }

    override fun getPrivateKey(): PrivateKey = key
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "GreyOut"
}

/**
 * The no-computer setup. One-time flow for a tester:
 *
 *  1. Turn on Developer options and Wireless debugging (on Wi-Fi).
 *  2. Tap "Pair device with pairing code". The accessibility service reads the code and port
 *     off that screen ([onSettingsScreen]) and pairs.
 *  3. GreyOut connects to adb, starts the helper ([RootHelper]) with shell rights and grants
 *     itself WRITE_SECURE_SETTINGS.
 *
 * After a reboot the service calls [ensureHelper], which turns Wireless debugging back on
 * (allowed once the permission is held), reconnects and restarts the helper.
 */
object AdbSetup {
    /** adb was reachable, but the helper process was not running after the start command. */
    private class HelperStartException : IllegalStateException("the helper did not start")

    private const val TAG = "GreyOut"
    private const val PKG = "com.hcbc.greyout"
    private const val KEY_PAIRED = "adb_paired"
    private const val ARMED_MS = 15 * 60 * 1000L
    private const val RETRY_MS = 30_000L
    private const val SHELL_TIMEOUT_MS = 15_000L

    enum class State { IDLE, WAITING_FOR_CODE, PAIRING, CONNECTING, READY, FAILED }

    @Volatile var state = State.IDLE
        private set
    /** A short, human-readable line for the setup screen. */
    @Volatile var message = ""
        private set

    val supported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var connection: AdbConnection? = null
    @Volatile private var armedUntil = 0L
    @Volatile private var busy = false
    @Volatile private var lastAttempt = 0L
    /** Ports seen on the Wireless debugging screen, tried if network discovery fails. */
    private val seenPorts = LinkedHashSet<Int>()

    private val codePattern = Regex("""^\d{3}\s?\d{3}$""")
    private val addressPattern = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}:(\d{2,5})\b""")

    fun isPaired(ctx: Context) = Prefs.of(ctx).getBoolean(KEY_PAIRED, false)

    fun developerOptionsOn(ctx: Context) = Settings.Global.getInt(
        ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    fun wirelessDebuggingOn(ctx: Context) =
        Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1

    /** True while the service should read the Settings screen for a pairing code. */
    val wantsPairingCode get() =
        state == State.WAITING_FOR_CODE && System.currentTimeMillis() < armedUntil

    /** The tester pressed "Start setup": watch for the pairing screen for a while. */
    fun arm() {
        armedUntil = System.currentTimeMillis() + ARMED_MS
        state = State.WAITING_FOR_CODE
        message = "Waiting for the pairing code screen…"
    }

    /**
     * Called by the accessibility service with the text on the current Settings window.
     * The pairing dialog shows a 6-digit code and an "IP address & port"; the main Wireless
     * debugging page shows only an address, which is the port to connect to later.
     */
    fun onSettingsScreen(ctx: Context, texts: List<String>) {
        var code: String? = null
        var port: Int? = null
        for (t in texts) {
            val s = t.trim()
            if (code == null && codePattern.matches(s)) code = s.replace(" ", "")
            if (port == null) addressPattern.find(s)?.let { port = it.groupValues[1].toIntOrNull() }
        }
        val p = port ?: return
        if (code == null) {
            synchronized(seenPorts) { seenPorts.add(p) }
            return
        }
        if (!wantsPairingCode || busy) return
        pair(ctx.applicationContext, code, p)
    }

    private fun pair(ctx: Context, code: String, port: Int) {
        busy = true
        state = State.PAIRING
        message = "Pairing…"
        toast(ctx, "GreyOut: pairing code found, pairing…")
        worker.execute {
            try {
                val ok = connection(ctx).pair("127.0.0.1", port, code)
                if (!ok) throw IllegalStateException("pairing was refused")
                Prefs.of(ctx).edit().putBoolean(KEY_PAIRED, true).apply()
                toast(ctx, "GreyOut: paired ✓ Finishing setup…")
                Thread.sleep(1500) // let the pairing dialog close and adb settle
                connectAndSetUp(ctx, announce = true)
            } catch (e: Throwable) {
                Log.w(TAG, "adb pairing failed", e)
                if (isPaired(ctx)) {
                    // Pairing itself worked; only the follow-up failed. The service retries.
                    fail("Paired, but setup didn't finish: " +
                        "${e.message ?: e.javaClass.simpleName}. Tap Retry.")
                } else {
                    fail("Pairing failed: ${e.message ?: e.javaClass.simpleName}. " +
                        "Tap “Pair device with pairing code” again.")
                    // Stay armed so a fresh code on screen is picked up.
                    state = State.WAITING_FOR_CODE
                }
            } finally {
                busy = false
            }
        }
    }

    /**
     * Makes sure the helper is running, if this phone has been paired. Safe to call often:
     * it does nothing while busy, when the helper is already connected, or right after a try.
     */
    fun ensureHelper(ctx: Context, force: Boolean = false) {
        if (!supported || busy || !isPaired(ctx)) return
        if (ScreenEffects.helperConnected && !force) return
        val now = System.currentTimeMillis()
        if (!force && now - lastAttempt < RETRY_MS) return
        lastAttempt = now
        busy = true
        val app = ctx.applicationContext
        worker.execute {
            try {
                connectAndSetUp(app, announce = force)
            } catch (e: Throwable) {
                Log.w(TAG, "adb reconnect failed", e)
                fail(when (e) {
                    is HelperStartException ->
                        "Connected, but the helper didn't start. Tap Retry."
                    else -> "Couldn't reach Wireless debugging. Check Wi-Fi and Wireless " +
                        "debugging are on, then tap Retry. If it keeps failing, pair again."
                })
            } finally {
                busy = false
            }
        }
    }

    private fun connectAndSetUp(ctx: Context, announce: Boolean) {
        state = State.CONNECTING
        message = "Connecting to Wireless debugging…"
        val adb = connection(ctx)

        // After a reboot Wireless debugging is off; we may turn it back on once we hold
        // WRITE_SECURE_SETTINGS. It only comes up while the phone is on Wi-Fi.
        if (!wirelessDebuggingOn(ctx) && ScreenEffects.canWriteSecureSettings(ctx)) {
            runCatching { Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", 1) }
            Thread.sleep(3000)
        }

        if (!connect(ctx, adb)) throw IllegalStateException("could not connect to adb")
        Log.i(TAG, "adb connected")
        try {
            message = "Starting the helper…"
            val apk = ctx.applicationInfo.sourceDir
            // Stop any old helper. This must be its own command: `pkill -f` matches whole
            // command lines, so in one combined command it would match the helper's name in
            // the start part and kill the very shell running it. The [R] keeps the pattern
            // from matching itself.
            shell(adb, "pkill -f 'greyout.[R]ootHelper'; echo cleaned")
            // Start the helper detached, so it outlives this adb connection.
            shell(adb, "(CLASSPATH=$apk nohup app_process /system/bin $PKG.RootHelper " +
                ">/dev/null 2>&1 &); sleep 1; echo started")
            val running = shell(adb, "ps -A -o ARGS | grep -c 'greyout.[R]ootHelper'").trim()
            if ((running.toIntOrNull() ?: 0) < 1) throw HelperStartException()
            // Last, because granting a permission can restart the app.
            if (!ScreenEffects.canWriteSecureSettings(ctx)) {
                shell(adb, "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS")
            }
        } finally {
            runCatching { adb.disconnect() }
        }
        state = State.READY
        message = "Set up on this phone."
        if (announce) toast(ctx, "GreyOut: all set ✓ You can go back to GreyOut.")
    }

    private fun connect(ctx: Context, adb: AdbConnection): Boolean {
        runCatching { if (adb.isConnected) adb.disconnect() }
        // Preferred: find the adb port through the phone's own network discovery.
        val found = runCatching { adb.connectTls(ctx, 8000) }
            .onFailure { Log.w(TAG, "adb discovery failed", it) }
            .getOrDefault(false)
        if (found) return true
        // Fallback: ports read off the Wireless debugging screen.
        val ports = synchronized(seenPorts) { seenPorts.toList().reversed() }
        for (port in ports) {
            val ok = runCatching { adb.connect("127.0.0.1", port) }
                .onFailure { Log.w(TAG, "adb connect to $port failed", it) }
                .getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    /** Runs one shell command over adb and returns its output. */
    private fun shell(adb: AdbConnection, command: String): String {
        val out = StringBuilder()
        Log.i(TAG, "adb shell> $command")
        // A command that never answers must not block setup for good: after a while, drop
        // the connection, which makes the read below fail.
        val watchdog = Runnable {
            Log.w(TAG, "adb shell timed out: $command")
            thread { runCatching { adb.disconnect() } }
        }
        main.postDelayed(watchdog, SHELL_TIMEOUT_MS)
        try { adb.openStream("shell:$command").use { stream ->
            val input = stream.openInputStream()
            val buffer = ByteArray(4096)
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.append(String(buffer, 0, n))
                }
            } catch (_: java.io.IOException) {
                // The stream closes when the command finishes.
            }
        } } finally {
            main.removeCallbacks(watchdog)
        }
        Log.i(TAG, "adb shell: $command -> ${out.toString().trim()}")
        return out.toString()
    }

    private fun connection(ctx: Context): AdbConnection =
        connection ?: AdbConnection(ctx).also { connection = it }

    private fun fail(text: String) {
        state = State.FAILED
        message = text
    }

    private fun toast(ctx: Context, text: String) {
        main.post { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }
    }
}
