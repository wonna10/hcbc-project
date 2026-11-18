package com.hcbc.greyout

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import kotlin.concurrent.thread

/**
 * A tiny privileged helper that ships inside the app's own APK. You start it as root over adb
 * (see scripts/start-helper.sh):
 *
 *   CLASSPATH=$(pm path com.hcbc.greyout | cut -d: -f2) app_process /system/bin com.hcbc.greyout.RootHelper
 *
 * It listens on 127.0.0.1:[PORT]. The app sends lines like "S 0.42 com.some.app" (saturation,
 * then the app in front) and the helper applies it in one of two ways:
 *
 *  - Real phone, no root (started from plain `adb shell`): Android's per-app layer saturation
 *    (the mechanism Digital Wellbeing uses), applied to the app in front plus the system bars.
 *    The shell user may call it and it takes effect at once. Whole-display saturation
 *    (`cmd color_display set-saturation`) is not used: Android eases every change in slowly
 *    and restarts the ease on each new value, so a stream of small steps barely moves the
 *    screen until the stream stops.
 *  - Real phone with root: whole-display saturation through SurfaceFlinger (transaction 1022).
 *  - Emulator: per-app layer saturation too, because the virtual display driver ignores
 *    display colour matrices, with GPU composition forced so the change is really drawn.
 *
 * When the app disconnects (for example the service is turned off), colour is restored.
 */
object RootHelper {
    const val PORT = 47474
    /**
     * Sent in the greeting. Raise it whenever the helper's behaviour changes, so an app that
     * has just been updated replaces a helper still running the old code.
     */
    const val VERSION = 2

    private const val CALLER = "com.hcbc.greyout"
    private const val SYSTEM_UI = "com.android.systemui"

    @Volatile private var activeClient: Socket? = null
    private var perAppMode = false
    /** True when running as root (uid 0); false when started from plain `adb shell`. */
    private val isRoot = android.os.Process.myUid() == 0
    private var lastSat = -1f
    private val pending = java.util.concurrent.atomic.AtomicReference<Pair<Float, String?>?>(null)
    private val wake = java.util.concurrent.Semaphore(0)
    /** Per-app mode: package to the saturation level (0-100) we last applied to it. */
    private val applied = HashMap<String, Int>()

    @JvmStatic
    fun main(args: Array<String>) {
        log("starting, uid=${android.os.Process.myUid()}")

        // The emulator's virtual display hardware ignores colour matrices. Forcing GPU
        // composition ("Disable HW overlays") makes SurfaceFlinger apply them itself.
        // Real phones don't need this, but it's harmless there.
        val emulator = isEmulator()
        perAppMode = (emulator || !isRoot || "--per-app" in args) && "--global" !in args
        if (perAppMode && emulator) {
            sh("service call SurfaceFlinger 1008 i32 1")
            log("emulator: per-app saturation, GPU composition forced")
        } else if (perAppMode) {
            log("per-app saturation" + if (isRoot) " (root)" else " (shell, no root)")
        } else {
            log("whole-display saturation" + if (isRoot) " (root)" else " (shell, no root)")
        }

        leaveAdbCgroup()

        // Start from full colour, in case an earlier helper was killed while the screen was grey.
        restoreLeftovers()
        applySaturation(1f, null)
        Runtime.getRuntime().addShutdownHook(Thread { applySaturation(1f, null) })

        // Requests can arrive faster than they can be applied. This thread always applies the
        // newest one and drops any it skipped, so the screen never lags behind a backlog.
        thread(isDaemon = true, name = "saturation") {
            while (true) {
                wake.acquire()
                val request = pending.getAndSet(null) ?: continue
                applySaturation(request.first, request.second)
            }
        }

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
                write(((if (perAppMode) "MODE per-app" else "MODE global") + " $VERSION\n").toByteArray())
                flush()
            }
            client.getInputStream().bufferedReader().forEachLine { line ->
                val parts = line.trim().split(" ")
                when (parts.getOrNull(0)) {
                    "S" -> parts.getOrNull(1)?.toFloatOrNull()?.let {
                        requestSaturation(it, parts.getOrNull(2))
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (activeClient === client) {
                log("app disconnected: restoring colour")
                requestSaturation(1f, null)
                activeClient = null
            }
            client.runCatching { close() }
        }
    }

    private fun requestSaturation(s: Float, foreground: String?) {
        pending.set(s to foreground)
        wake.release()
    }

    /**
     * Processes started through adb live in adbd's control group, and Android kills the whole
     * group when adbd restarts (for example when Wireless debugging is switched off). Moving
     * to a root group lets the helper outlive that. Best effort: not every phone allows it.
     */
    private fun leaveAdbCgroup() {
        val pid = android.os.Process.myPid().toString()
        val candidates = listOf(
            "/sys/fs/cgroup/cgroup.procs", "/acct/cgroup.procs",
            "/dev/cg2_bpf/cgroup.procs", "/dev/memcg/apps/cgroup.procs")
        val moved = candidates.firstOrNull { path ->
            runCatching { File(path).writeText(pid) }.isSuccess
        }
        log(if (moved != null) "moved out of adb's process group ($moved)"
            else "could not leave adb's process group; the helper may stop if adb restarts")
    }

    /** Android's colour service, called directly: far faster than launching `cmd` each time. */
    private val colorDisplay: Any? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "color_display")
            Class.forName("android.hardware.display.IColorDisplayManager\$Stub")
                .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        }.onFailure { log("direct colour service not available: $it") }.getOrNull()
    }
    private var directWorks = true

    private fun setDisplaySaturation(level: Int) {
        if (directWorks) {
            val service = colorDisplay
            val ok = service != null && runCatching {
                service.javaClass.getMethod("setSaturationLevel", Int::class.javaPrimitiveType)
                    .invoke(service, level)
            }.onFailure { log("direct saturation call failed, using cmd: ${it.cause ?: it}") }.isSuccess
            if (ok) return
            directWorks = false
        }
        sh("cmd color_display set-saturation $level")
    }

    @Synchronized
    private fun applySaturation(s: Float, foreground: String?) {
        val v = s.coerceIn(0f, 1f)
        if (!perAppMode) {
            // Shell mode works in whole percent, so skip steps that round to the same value.
            val step = if (isRoot) v else Math.round(v * 100) / 100f
            if (step == lastSat) return
            lastSat = step
            if (isRoot) {
                sh("service call SurfaceFlinger 1022 f " + String.format(Locale.US, "%.3f", v))
            } else {
                setDisplaySaturation(Math.round(v * 100))
            }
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
                if (pkg !in applied) remember(pkg)
                setLayerSaturation(pkg, level)
                applied[pkg] = level
            }
        }
    }

    /**
     * Per-app saturation stays set in the system until someone resets it, even if this helper
     * is killed. So every package we touch is noted in a file, and the next helper to start
     * gives those packages their colour back.
     */
    private val touchedFile = File("/data/local/tmp/greyout-touched")

    private fun remember(pkg: String) {
        runCatching { touchedFile.appendText(pkg + "\n") }
    }

    private fun restoreLeftovers() {
        if (!perAppMode) {
            if (!isRoot) setDisplaySaturation(100) // an older helper version may have set this
            return
        }
        val pkgs = runCatching { touchedFile.readLines() }.getOrDefault(emptyList())
            .map { it.trim() }.filter { it.isNotEmpty() }.toSet() + SYSTEM_UI
        for (pkg in pkgs) setLayerSaturation(pkg, 100)
        runCatching { touchedFile.writeText("") }
        if (!isRoot) setDisplaySaturation(100)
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
