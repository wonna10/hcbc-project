package com.hcbc.greyout

import java.io.OutputStreamWriter
import java.io.Writer
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

/**
 * The app's side of [RootHelper]: a persistent localhost connection. Only call it from a
 * background thread.
 */
class RootBridge {
    @Volatile var connected = false
        private set

    /** True when the helper desaturates app by app instead of the whole display. */
    @Volatile var perAppMode = false
        private set

    private var socket: Socket? = null
    private var out: Writer? = null
    private var lastAttempt = 0L
    private var lastAliveCheck = 0L

    /** Tries to connect, at most once every 2 s. */
    fun ensureConnected(): Boolean {
        if (socket != null) return true
        val now = System.currentTimeMillis()
        if (now - lastAttempt < 2000) return false
        lastAttempt = now
        return try {
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", RootHelper.PORT), 300)
            s.tcpNoDelay = true
            // The helper greets with its mode and version ("MODE per-app 2").
            s.soTimeout = 1000
            val greeting = runCatching {
                s.getInputStream().bufferedReader().readLine()
            }.getOrNull().orEmpty().trim().split(" ")
            if (greeting.getOrNull(2)?.toIntOrNull() != RootHelper.VERSION) {
                // A helper left over from before an app update. Don't use it; AdbSetup will
                // replace it because the app reports no helper connected.
                runCatching { s.close() }
                return false
            }
            perAppMode = greeting.getOrNull(1) == "per-app"
            socket = s
            out = OutputStreamWriter(s.getOutputStream())
            connected = true
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    /**
     * Notices a helper that has gone away (killed, or replaced by a new one). A dead socket
     * otherwise looks fine until the next write, which may be minutes away at a steady level.
     * The helper never sends anything after its greeting, so a read either times out
     * (still alive) or reports the end of the stream (gone).
     */
    fun checkAlive() {
        val s = socket ?: return
        val now = System.currentTimeMillis()
        if (now - lastAliveCheck < 2000) return
        lastAliveCheck = now
        try {
            s.soTimeout = 1
            if (s.getInputStream().read() < 0) close()
        } catch (_: java.net.SocketTimeoutException) {
            // Nothing to read: the helper is still there.
        } catch (_: Exception) {
            close()
        }
    }

    /** [foreground] is the app in front; the helper needs it in per-app mode. */
    fun setSaturation(v: Float, foreground: String?): Boolean {
        if (!ensureConnected()) return false
        return try {
            out!!.write(String.format(Locale.US, "S %.3f %s\n", v, foreground ?: ""))
            out!!.flush()
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
        out = null
        connected = false
    }
}
