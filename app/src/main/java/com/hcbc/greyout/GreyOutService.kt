package com.hcbc.greyout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * Watches which app is in the foreground. While a target app (e.g. TikTok) is open it adds
 * up "scroll time" and pushes the screen towards grey. Outside those apps the time drains
 * back at [RECOVERY_SPEED] times the speed, so colour returns during a break.
 */
class GreyOutService : AccessibilityService() {

    companion object {
        /** How much faster colour returns than it drains. */
        const val RECOVERY_SPEED = 2f
        private const val TICK_MS = 250L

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
        usedSeconds = Prefs.of(this).getFloat(Prefs.KEY_USED_SECONDS, 0f)
        handler.post(tick)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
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
        val enabled = Prefs.enabled(this)
        val fade = Prefs.fadeSeconds(this).coerceAtLeast(5).toFloat()
        val inTarget = enabled && isInTargetApp()

        usedSeconds = if (inTarget) {
            (usedSeconds + dt).coerceAtMost(fade)
        } else {
            (usedSeconds - dt * RECOVERY_SPEED).coerceAtLeast(0f)
        }
        if (usedSeconds > fade) usedSeconds = fade // if the fade time was shortened

        level = previewLevel ?: if (enabled) usedSeconds / fade else 0f
        effects.apply(level, Prefs.showBadge(this), inTarget, foregroundPackage)
        persist()
    }

    private fun persist(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPersist < 5000) return
        lastPersist = now
        Prefs.of(this).edit().putFloat(Prefs.KEY_USED_SECONDS, usedSeconds).apply()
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
        instance = null
    }
}
