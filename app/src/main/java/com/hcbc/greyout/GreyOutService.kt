package com.hcbc.greyout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Watches which app is in the foreground. While a target app (e.g. TikTok) is open it adds
 * up "scroll time" and pushes the screen towards grey. Outside those apps the time drains
 * back in a fixed time ([RECOVERY_SECONDS] from fully drained), so everything returns
 * quickly during a break however long the drain is set to.
 */
class GreyOutService : AccessibilityService() {

    companion object {
        /**
         * Seconds to recover from fully drained to normal. Fixed, so a 60-minute drain
         * recovers as fast as a 15-second one.
         */
        const val RECOVERY_SECONDS = 10f
        private const val TICK_MS = 250L
        /** Give a helper that is already running time to connect before starting another. */
        private const val STARTUP_GRACE_TICKS = 32
        private const val SETTINGS_PACKAGE = "com.android.settings"
        private const val MAX_NODES = 400

        /** Packages whose windows should not count as "you switched apps". */
        private val IGNORED = setOf(
            "com.android.systemui",
            "android",
        )

        @Volatile var instance: GreyOutService? = null
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var effects: ScreenEffects
    private lateinit var sound: SoundEffects
    private lateinit var power: PowerManager

    var foregroundPackage: String? = null
        private set
    var usedSeconds = 0f
        private set
    var level = 0f
        private set

    /** When non-null, the UI preview slider is controlling the level directly. */
    @Volatile var previewLevel: Float? = null

    private var lastPersist = 0L
    private var ticks = 0

    private val tick = object : Runnable {
        override fun run() {
            step(TICK_MS / 1000f)
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        power = getSystemService(Context.POWER_SERVICE) as PowerManager
        effects = ScreenEffects(this)
        sound = SoundEffects(this)
        usedSeconds = Prefs.of(this).getFloat(Prefs.KEY_USED_SECONDS, 0f)
        handler.post(tick)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        refreshForeground(event.packageName?.toString())
    }

    /**
     * Works out which app is really in front. Events can arrive late or out of order (for
     * example the launcher reporting after another app has already opened), so ask Android
     * for the active window and only fall back to the event's package if that fails.
     */
    private fun refreshForeground(eventPackage: String? = null) {
        val active = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        val pkg = active ?: eventPackage ?: return
        if (pkg in IGNORED || isKeyboard(pkg)) return
        foregroundPackage = pkg
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    fun resetUsage() {
        usedSeconds = 0f
        persist(force = true)
    }

    fun isInTargetApp(): Boolean =
        power.isInteractive && foregroundPackage in Prefs.targets(this)

    private fun step(dt: Float) {
        // Safety net: re-check the active window about once a second.
        if (++ticks % 4 == 0) refreshForeground()

        // No-computer setup: read the pairing code off the Wireless debugging screen, and
        // keep the helper running (for example after a reboot) once this phone is paired.
        if (ticks % 2 == 0 && AdbSetup.wantsPairingCode) readSettingsScreen()
        if (ticks % 4 == 0 && ticks > STARTUP_GRACE_TICKS) AdbSetup.ensureHelper(this)

        val enabled = Prefs.enabled(this)
        val fade = Prefs.fadeSeconds(this).coerceAtLeast(5).toFloat()
        val inTarget = enabled && isInTargetApp()

        usedSeconds = if (inTarget) {
            (usedSeconds + dt).coerceAtMost(fade)
        } else {
            (usedSeconds - dt * fade / RECOVERY_SECONDS).coerceAtLeast(0f)
        }
        if (usedSeconds > fade) usedSeconds = fade // if the fade time was shortened

        level = previewLevel ?: if (enabled) usedSeconds / fade else 0f
        // Every effect follows the same level; each one can be switched off on its own.
        effects.apply(
            colourLevel = if (Prefs.fxColour(this)) level else 0f,
            feedLevel = if (Prefs.fxFeed(this)) level else 0f,
            progress = level,
            showBadge = Prefs.showBadge(this),
            inTargetApp = inTarget,
            foreground = foregroundPackage,
        )
        sound.setLevel(if (Prefs.fxSound(this)) level else 0f)
        persist()
    }

    private fun persist(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPersist < 5000) return
        lastPersist = now
        Prefs.of(this).edit().putFloat(Prefs.KEY_USED_SECONDS, usedSeconds).apply()
    }

    /** Collects the visible text of the Settings window and hands it to [AdbSetup]. */
    private fun readSettingsScreen() {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return
        if (root.packageName?.toString() != SETTINGS_PACKAGE) return
        val texts = ArrayList<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        AdbSetup.onSettingsScreen(this, texts)
    }

    private fun isKeyboard(pkg: String): Boolean {
        val ime = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return ime != null && ime.startsWith("$pkg/")
    }

    private fun shutdown() {
        if (instance !== this) return
        handler.removeCallbacks(tick)
        persist(force = true)
        effects.release()
        sound.release()
        instance = null
    }
}
