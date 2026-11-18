package com.hcbc.greyout

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Turns a "greyness level" (0 = full colour, 1 = fully grey) into something visible on screen.
 *
 * It uses up to three methods, best first:
 *  1. Root: SurfaceFlinger saturation, a true and smooth fade from colour to grey. This
 *     goes through [RootHelper] (started over adb) or, on a Magisk-style phone, through `su`.
 *  2. No root: a grey "wash" overlay above every app that grows stronger. It can't remove
 *     colour, but it fades and dims it convincingly.
 *  3. At level 1: system Grayscale colour correction (needs WRITE_SECURE_SETTINGS), so the
 *     screen goes truly black and white and the wash fades away.
 */
class ScreenEffects(private val service: AccessibilityService) {

    companion object {
        private const val TAG = "GreyOut"
        private const val MAX_WASH_ALPHA = 0.6f
        private const val WASH_COLOR = 0xFF6E6E6E.toInt()

        private const val DALTONIZER_ENABLED = "accessibility_display_daltonizer_enabled"
        private const val DALTONIZER_MODE = "accessibility_display_daltonizer"
        private const val MODE_MONOCHROMACY = 0
        private const val KEY_WE_ENABLED = "we_enabled_grayscale"

        fun canWriteSecureSettings(ctx: Context) =
            ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED

        /** Set once the `su` check has run; null means not checked yet. */
        @Volatile var hasRoot: Boolean? = null
            private set

        /** True while the app is connected to [RootHelper]. */
        @Volatile var helperConnected = false
            private set

        /** True when a real colour-to-grey fade is available (helper or su). */
        val smoothFade get() = helperConnected || hasRoot == true
    }

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val shell = Executors.newSingleThreadExecutor()

    private var root: FrameLayout? = null
    private lateinit var wash: View
    private lateinit var badge: TextView
    private var feed: FeedSlowdown? = null

    private val bridge = RootBridge()
    @Volatile private var lastSaturation = 1f
    private var lastForeground: String? = null
    private var lastProbe = 0L
    /** Saved in prefs so we still undo it if the app is killed while the screen is grey. */
    private var weEnabledGrayscale = Prefs.of(service).getBoolean(KEY_WE_ENABLED, false)
        set(value) {
            field = value
            Prefs.of(service).edit().putBoolean(KEY_WE_ENABLED, value).apply()
        }
    private var lastLevel = -1f
    private var washTarget = 0f

    init {
        shell.execute { hasRoot = checkRoot() }
    }

    /**
     * [colourLevel] and [feedLevel] are 0 when that effect is switched off. [progress] is the
     * overall level and only drives the message at the top of the screen.
     */
    fun apply(
        colourLevel: Float,
        feedLevel: Float,
        progress: Float,
        showBadge: Boolean,
        inTargetApp: Boolean,
        foreground: String?,
    ) {
        val l = colourLevel.coerceIn(0f, 1f)
        ensureOverlay()
        feed?.setLevel(feedLevel.coerceIn(0f, 1f))
        // In the helper's per-app mode the system doesn't desaturate our overlay, so the
        // still pictures must lose their colour here. Every other method greys the whole
        // display, overlay included.
        feed?.setSaturation(if (bridge.connected && bridge.perAppMode) 1f - l else 1f)
        val full = l >= 0.999f

        probeHelper()

        if (smoothFade) {
            // A true colour fade. The wash and the system grayscale aren't needed.
            setSaturation(1f - l, foreground)
            wash.animate().cancel()
            wash.alpha = 0f
            washTarget = 0f
        } else {
            // At full level the system grayscale takes over, so fade the wash out
            // and keep full contrast.
            val target = if (full && grayscaleActiveOrPossible()) 0f else l * MAX_WASH_ALPHA
            if (abs(washTarget - target) > 0.001f) {
                wash.animate().cancel()
                if (full && lastLevel < 0.999f) {
                    // Hand over to the real grayscale with a smooth cross-fade.
                    wash.animate().alpha(target).setDuration(1500).start()
                } else {
                    wash.alpha = target
                }
                washTarget = target
            }
        }

        if (full && !smoothFade) enableSystemGrayscale() else disableSystemGrayscale()

        // Badge
        val p = progress.coerceIn(0f, 1f)
        if (showBadge && p > 0.005f) {
            badge.visibility = View.VISIBLE
            val left = ((1f - p) * 100).roundToInt()
            badge.text = when {
                p >= 0.999f -> "Time for a break? 🌿"
                inTargetApp -> "⏳ Draining… $left% left"
                else -> "🌈 Recovering… $left%"
            }
        } else {
            badge.visibility = View.GONE
        }
        lastLevel = l
    }

    fun release() {
        feed?.stop()
        feed = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        setSaturation(1f, null, force = true)
        disableSystemGrayscale()
        shell.execute {
            bridge.close()
            helperConnected = false
        }
        shell.shutdown()
    }

    // ---- Overlay -------------------------------------------------------------------------

    private fun ensureOverlay() {
        if (root != null) return
        val ctx = service
        wash = View(ctx).apply {
            setBackgroundColor(WASH_COLOR)
            alpha = 0f
        }
        badge = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            val padH = dp(14); val padV = dp(8)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xCC222222.toInt())
            }
            visibility = View.GONE
        }
        // Lowest layer: the still pictures for the "feed slows down" effect.
        val stills = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            visibility = View.GONE
        }
        feed = FeedSlowdown(service, stills)
        val frame = FrameLayout(ctx).apply {
            addView(stills, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(wash, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(badge, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(56) })
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            wm.addView(frame, lp)
            root = frame
        } catch (e: Exception) {
            Log.e(TAG, "Could not add overlay", e)
        }
    }

    private fun dp(v: Int) = (v * service.resources.displayMetrics.density).roundToInt()

    // ---- System grayscale (colour correction) -----------------------------------------------

    private fun grayscaleActiveOrPossible() =
        weEnabledGrayscale || canWriteSecureSettings(service)

    private fun enableSystemGrayscale() {
        if (weEnabledGrayscale) return
        if (!canWriteSecureSettings(service)) return
        val cr = service.contentResolver
        // Don't take over if the user already had colour correction on.
        if (Settings.Secure.getInt(cr, DALTONIZER_ENABLED, 0) == 1) return
        try {
            Settings.Secure.putInt(cr, DALTONIZER_MODE, MODE_MONOCHROMACY)
            Settings.Secure.putInt(cr, DALTONIZER_ENABLED, 1)
            weEnabledGrayscale = true
        } catch (e: SecurityException) {
            Log.w(TAG, "WRITE_SECURE_SETTINGS not granted", e)
        }
    }

    private fun disableSystemGrayscale() {
        if (!weEnabledGrayscale) return
        try {
            Settings.Secure.putInt(service.contentResolver, DALTONIZER_ENABLED, 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not disable grayscale", e)
        }
        weEnabledGrayscale = false
    }

    // ---- Root: SurfaceFlinger saturation ---------------------------------------------------

    /** Looks for the root helper in the background (the bridge limits how often it tries). */
    private fun probeHelper() {
        if (shell.isShutdown) return
        val now = System.currentTimeMillis()
        if (now - lastProbe < 1000) return
        lastProbe = now
        shell.execute {
            bridge.checkAlive()
            if (!bridge.connected && bridge.ensureConnected()) {
                lastSaturation = -1f // make the next tick send the current value
            }
            helperConnected = bridge.connected
        }
    }

    private fun setSaturation(s: Float, foreground: String?, force: Boolean = false) {
        val v = s.coerceIn(0f, 1f)
        // Send small steps, but always send the exact end points (0 and 1) and app switches.
        val endPoint = (v == 0f || v == 1f) && v != lastSaturation
        val appChanged = foreground != lastForeground
        if (!force && !endPoint && !appChanged && abs(v - lastSaturation) < 0.004f) return
        lastSaturation = v
        lastForeground = foreground
        if (shell.isShutdown) return
        shell.execute {
            val sent = bridge.connected && bridge.setSaturation(v, foreground)
            helperConnected = bridge.connected
            if (!sent && hasRoot == true) {
                runSu("service call SurfaceFlinger 1022 f %.3f".format(java.util.Locale.US, v))
            }
        }
    }

    private fun checkRoot(): Boolean = try {
        val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor() == 0 && out.contains("uid=0")
    } catch (_: Exception) {
        false
    }

    private fun runSu(cmd: String) {
        try {
            ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start().waitFor()
        } catch (e: Exception) {
            Log.w(TAG, "su failed: $cmd", e)
        }
    }
}
