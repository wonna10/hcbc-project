package com.hcbc.greyout

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * "Feed slows down": the app in front appears to run at a few frames per second and slowly
 * blurs.
 *
 * We can't slow another app down, so we fake it. The accessibility service takes a picture of
 * the app's window a few times a second (Android 14+) and shows that still picture in the
 * overlay, on top of the live app. The eye sees only the stills, so the feed looks choppy.
 * Touches pass straight through, so scrolling still works; it just looks laggy. The blur is
 * applied to the still picture.
 *
 * Android limits window screenshots to about 3 per second, so that is the fastest "choppy"
 * rate; it slows further as the level rises.
 */
class FeedSlowdown(private val service: AccessibilityService, private val view: ImageView) {

    companion object {
        /** Below this level the effect is off. */
        private const val START = 0.15f
        /** Android's minimum gap between screenshots is 333 ms. */
        private const val FASTEST_MS = 340L
        private const val SLOWEST_MS = 1000L
        private const val MAX_BLUR_DP = 14f

        val supported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        /** True while still pictures are being shown. */
        @Volatile var active = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private val density = service.resources.displayMetrics.density
    private val bounds = Rect()

    private var strength = 0f
    private var running = false
    private var inFlight = false
    private var current: Bitmap? = null
    private var lastBlurPx = -1f
    private var lastSaturation = 1f

    private val captureTick = Runnable { capture() }

    fun setLevel(level: Float) {
        if (!supported || level < START) {
            stop()
            return
        }
        strength = ((level - START) / (1f - START)).coerceIn(0f, 1f)
        // Cross-fade the stills in over the first part of the range, then fully cover the app.
        view.alpha = if (current == null) 0f else (strength * 3f).coerceAtMost(1f)
        setBlur(strength * MAX_BLUR_DP * density)
        if (!running) {
            running = true
            active = true
            view.visibility = View.VISIBLE
            handler.post(captureTick)
        }
    }

    fun stop() {
        if (!running && current == null) return
        running = false
        active = false
        handler.removeCallbacks(captureTick)
        view.visibility = View.GONE
        view.setImageDrawable(null)
        current?.recycle()
        current = null
    }

    /** 1 = full colour, 0 = grey. Applied to the still pictures only. */
    fun setSaturation(saturation: Float) {
        val s = saturation.coerceIn(0f, 1f)
        if (kotlin.math.abs(s - lastSaturation) < 0.004f && !(s == 1f && lastSaturation != 1f)) return
        lastSaturation = s
        view.colorFilter =
            if (s >= 1f) null
            else ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(s) })
    }

    private fun intervalMs() = (FASTEST_MS + (SLOWEST_MS - FASTEST_MS) * strength).toLong()

    private fun capture() {
        if (!running) return
        handler.postDelayed(captureTick, intervalMs())
        if (inFlight || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return

        val window = runCatching { service.rootInActiveWindow }.getOrNull() ?: return
        window.getBoundsInScreen(bounds)
        val target = Rect(bounds)
        if (target.isEmpty) return

        inFlight = true
        try {
            service.takeScreenshotOfWindow(window.windowId, service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        inFlight = false
                        val buffer = result.hardwareBuffer
                        val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        buffer.close()
                        if (bitmap == null) return
                        if (!running) {
                            bitmap.recycle()
                            return
                        }
                        show(bitmap, target)
                    }

                    override fun onFailure(errorCode: Int) {
                        inFlight = false
                    }
                })
        } catch (_: Exception) {
            inFlight = false
        }
    }

    private fun show(bitmap: Bitmap, target: Rect) {
        val lp = view.layoutParams as FrameLayout.LayoutParams
        if (lp.leftMargin != target.left || lp.topMargin != target.top ||
            lp.width != target.width() || lp.height != target.height()) {
            lp.leftMargin = target.left
            lp.topMargin = target.top
            lp.width = target.width()
            lp.height = target.height()
            view.layoutParams = lp
        }
        // Leave the status and navigation bars live, so the clock and gestures look normal.
        view.clipBounds = barFreeArea(target)

        val old = current
        current = bitmap
        view.setImageBitmap(bitmap)
        view.alpha = (strength * 3f).coerceAtMost(1f)
        old?.recycle()
    }

    /** The part of [target] (in the view's own coordinates) that isn't under a system bar. */
    private fun barFreeArea(target: Rect): Rect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val wm = service.getSystemService(WindowManager::class.java)
        val metrics = wm.currentWindowMetrics
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
        val screen = metrics.bounds
        val visible = Rect(
            screen.left + bars.left, screen.top + bars.top,
            screen.right - bars.right, screen.bottom - bars.bottom)
        if (!visible.intersect(target)) return null
        visible.offset(-target.left, -target.top)
        return visible
    }

    private fun setBlur(px: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        // Only rebuild the effect when the radius changes by a visible amount.
        if (kotlin.math.abs(px - lastBlurPx) < 0.5f) return
        lastBlurPx = px
        view.setRenderEffect(
            if (px < 0.5f) null
            else RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP))
    }
}
