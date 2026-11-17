package com.hcbc.greyout

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import kotlin.concurrent.thread

/**
 * A tiny privileged helper that ships inside the app's own APK. You start it as root over adb
 * (see scripts/start-root-helper.sh):
 *
 *   CLASSPATH=$(pm path com.hcbc.greyout | cut -d: -f2) app_process /system/bin com.hcbc.greyout.RootHelper
 *
 * It listens on 127.0.0.1:[PORT]. The app sends lines like "S 0.42 com.some.app" (saturation,
 * then the app in front) and the helper applies it in one of two ways:
 *
 *  - Real phone: whole-display saturation through SurfaceFlinger (transaction 1022).
 *  - Emulator: the virtual display driver ignores display colour matrices, so the helper uses
 *    Android's per-app layer saturation instead (`cmd color_display set-layer-saturation`,
 *    the mechanism Digital Wellbeing uses), applied to the app in front plus the system bars,
 *    with GPU composition forced so the change is really drawn.
 *
 * When the app disconnects (for example the service is turned off), colour is restored.
 */
object RootHelper {
    const val PORT = 47474

    private const val CALLER = "com.hcbc.greyout"
    private const val SYSTEM_UI = "com.android.systemui"

    @Volatile private var activeClient: Socket? = null
    private var perAppMode = false
    private var lastSat = -1f
    /** Per-app mode: package to the saturation level (0-100) we last applied to it. */
    private val applied = HashMap<String, Int>()

    @JvmStatic
    fun main(args: Array<String>) {
        log("starting, uid=${android.os.Process.myUid()}")

        // The emulator's virtual display hardware ignores colour matrices. Forcing GPU
        // composition ("Disable HW overlays") makes SurfaceFlinger apply them itself.
        // Real phones don't need this, but it's harmless there.
        perAppMode = (isEmulator() || "--per-app" in args) && "--global" !in args
        if (perAppMode) {
            sh("service call SurfaceFlinger 1008 i32 1")
            log("emulator: per-app saturation, GPU composition forced")
        } else {
            log("whole-display saturation")
        }

        Runtime.getRuntime().addShutdownHook(Thread { setSaturation(1f, null) })

        val server = ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"))
        log("listening on 127.0.0.1:$PORT")
        while (true) {
            val client = server.accept()
            thread(isDaemon = true) { serve(client) }
        }
    }

    private fun serve(client: Socket) {
        activeClient?.runCatching { close() }
        activeClient = client
        log("app connected")
        try {
            // Tell the app which method is in use. In per-app mode its own overlay is not
            // desaturated by the system, so it has to grey its still pictures itself.
            client.getOutputStream().apply {
                write((if (perAppMode) "MODE per-app\n" else "MODE global\n").toByteArray())
                flush()
            }
            client.getInputStream().bufferedReader().forEachLine { line ->
                val parts = line.trim().split(" ")
                when (parts.getOrNull(0)) {
                    "S" -> parts.getOrNull(1)?.toFloatOrNull()?.let {
                        setSaturation(it, parts.getOrNull(2))
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (activeClient === client) {
                log("app disconnected: restoring colour")
                setSaturation(1f, null)
                activeClient = null
            }
            client.runCatching { close() }
        }
    }

    @Synchronized
    private fun setSaturation(s: Float, foreground: String?) {
        val v = s.coerceIn(0f, 1f)
        if (!perAppMode) {
            if (v == lastSat) return
            lastSat = v
            sh("service call SurfaceFlinger 1022 f " + String.format(Locale.US, "%.3f", v))
            return
        }

        val level = Math.round(v * 100)
        val wanted = if (level >= 100) emptySet() else setOfNotNull(foreground, SYSTEM_UI)
        // Give colour back to apps that are no longer in front.
        for (pkg in applied.keys.toList()) {
            if (pkg !in wanted) {
                setLayerSaturation(pkg, 100)
                applied.remove(pkg)
            }
        }
        for (pkg in wanted) {
            if (applied[pkg] != level) {
                setLayerSaturation(pkg, level)
                applied[pkg] = level
            }
        }
    }

    private fun setLayerSaturation(pkg: String, level: Int) {
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+"))) return
        sh("cmd color_display set-layer-saturation $level $CALLER $pkg")
    }

    private fun isEmulator(): Boolean =
        prop("ro.kernel.qemu") == "1" || prop("ro.boot.qemu") == "1" ||
            prop("ro.hardware").let { it == "ranchu" || it == "goldfish" }

    private fun prop(name: String) = runCatching {
        ProcessBuilder("getprop", name).start().inputStream.bufferedReader().readText().trim()
    }.getOrDefault("")

    private fun sh(cmd: String) {
        runCatching {
            ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).redirectOutput(File("/dev/null"))
                .start().waitFor()
        }
    }

    private fun log(msg: String) = println("[GreyOut root helper] $msg")
}
