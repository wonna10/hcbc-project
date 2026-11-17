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

    /** True when the helper desaturates app by app (emulator) instead of the whole display. */
    @Volatile var perAppMode = false
        private set

    private var socket: Socket? = null
    private var out: Writer? = null
    private var lastAttempt = 0L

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
            // The helper greets with its mode ("MODE per-app" or "MODE global").
            s.soTimeout = 1000
            perAppMode = runCatching {
                s.getInputStream().bufferedReader().readLine() == "MODE per-app"
            }.getOrDefault(false)
            socket = s
            out = OutputStreamWriter(s.getOutputStream())
            connected = true
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    /** [foreground] is the app in front; the helper needs it in per-app (emulator) mode. */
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
