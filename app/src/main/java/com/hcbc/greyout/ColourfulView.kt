package com.hcbc.greyout

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.ViewOutlineProvider

/**
 * A bright picture drawn in code (no image file): sunset sky, sun, rainbow, hills and balloons.
 * It sits above the presenter preview slider so there is something vivid on screen to watch
 * lose its colour.
 */
class ColourfulView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val density = resources.displayMetrics.density

    private val rainbow = intArrayOf(
        0xFFE53935.toInt(), 0xFFFB8C00.toInt(), 0xFFFDD835.toInt(),
        0xFF43A047.toInt(), 0xFF1E88E5.toInt(), 0xFF5E35B1.toInt(),
    )
    private val balloons = listOf(
        Triple(0.12f, 0.30f, 0xFFE91E63.toInt()),
        Triple(0.24f, 0.52f, 0xFF00BCD4.toInt()),
        Triple(0.80f, 0.20f, 0xFFFFC107.toInt()),
        Triple(0.90f, 0.46f, 0xFF8BC34A.toInt()),
        Triple(0.68f, 0.40f, 0xFF7E57C2.toInt()),
    )

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 16 * density)
            }
        }
        clipToOutline = true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        // Sky. Reset to an opaque colour first: the paint's alpha also applies to shaders,
        // and the previous frame ends on a translucent highlight.
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF1565C0.toInt(), 0xFF29B6F6.toInt(), 0xFFFFB74D.toInt(), 0xFFFF7043.toInt()),
            floatArrayOf(0f, 0.45f, 0.8f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)

        // Rainbow: six arcs centred below the middle of the picture
        paint.shader = null
        paint.style = Paint.Style.STROKE
        val band = h * 0.055f
        paint.strokeWidth = band
        val cx = w * 0.5f
        val cy = h * 0.92f
        rainbow.forEachIndexed { i, colour ->
            val r = h * 0.78f - i * band
            paint.color = colour
            rect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(rect, 180f, 180f, false, paint)
        }

        // Sun with a glow
        paint.style = Paint.Style.FILL
        val sunX = w * 0.5f
        val sunY = h * 0.70f
        val sunR = h * 0.17f
        paint.color = Color.WHITE
        paint.shader = RadialGradient(
            sunX, sunY, sunR * 2.2f,
            intArrayOf(0xCCFFF176.toInt(), 0x00FFF176), null, Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(sunX, sunY, sunR * 2.2f, paint)
        paint.shader = null
        paint.color = 0xFFFFEB3B.toInt()
        canvas.drawCircle(sunX, sunY, sunR, paint)

        // Hills
        drawHill(canvas, w, h, 0.74f, 0.10f, 0xFF2E7D32.toInt())
        drawHill(canvas, w, h, 0.84f, -0.07f, 0xFF66BB6A.toInt())

        // Balloons
        for ((bx, by, colour) in balloons) {
            val x = w * bx
            val y = h * by
            val r = h * 0.075f
            paint.color = Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density
            canvas.drawLine(x, y + r, x, y + r * 2.6f, paint)
            paint.style = Paint.Style.FILL
            paint.color = colour
            rect.set(x - r * 0.85f, y - r, x + r * 0.85f, y + r)
            canvas.drawOval(rect, paint)
            paint.color = 0x55FFFFFF
            canvas.drawCircle(x - r * 0.3f, y - r * 0.35f, r * 0.22f, paint)
        }
    }

    /** A rolling hill: [top] is its height as a fraction of the view, [tilt] slopes it. */
    private fun drawHill(canvas: Canvas, w: Float, h: Float, top: Float, tilt: Float, colour: Int) {
        path.reset()
        path.moveTo(0f, h * (top + tilt))
        path.cubicTo(w * 0.3f, h * (top - 0.12f), w * 0.7f, h * (top + 0.10f), w, h * (top - tilt))
        path.lineTo(w, h)
        path.lineTo(0f, h)
        path.close()
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = colour
        canvas.drawPath(path, paint)
    }
}
