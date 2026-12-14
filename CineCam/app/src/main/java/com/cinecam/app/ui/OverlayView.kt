package com.cinecam.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/** Draws the rule-of-thirds grid, horizon level and tap-to-focus ring over the viewfinder. */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val dp = resources.displayMetrics.density
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255); strokeWidth = 1f * dp
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2f * dp; strokeCap = Paint.Cap.ROUND }
    private val refPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255); strokeWidth = 2f * dp; strokeCap = Paint.Cap.ROUND
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = 0xFFFFC247.toInt()
    }

    var previewRect = RectF()
        set(v) { field = v; invalidate() }
    var showGrid = true
        set(v) { field = v; invalidate() }
    var showLevel = true
        set(v) { field = v; invalidate() }
    /** Device roll in degrees (0 = upright portrait, positive = rotated counter-clockwise). */
    var rollDeg = 0f
        set(v) { field = v; if (showLevel) invalidate() }

    private var focusX = 0f
    private var focusY = 0f
    private var focusStart = 0L

    fun showFocus(x: Float, y: Float) {
        focusX = x; focusY = y; focusStart = SystemClock.uptimeMillis(); invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val r = previewRect
        if (r.width() <= 0f) return

        if (showGrid) {
            for (i in 1..2) {
                val x = r.left + r.width() * i / 3f
                val y = r.top + r.height() * i / 3f
                canvas.drawLine(x, r.top, x, r.bottom, gridPaint)
                canvas.drawLine(r.left, y, r.right, y, gridPaint)
            }
        }

        if (showLevel) {
            val nearest = (rollDeg / 90f).roundToInt() * 90f
            val diff = rollDeg - nearest
            val cx = r.centerX(); val cy = r.centerY()
            val len = r.width() * 0.16f
            val level = abs(diff) < 1f
            levelPaint.color = if (level) 0xFF4CD964.toInt() else Color.WHITE
            // fixed reference ticks
            canvas.save()
            canvas.rotate(nearest, cx, cy)
            canvas.drawLine(cx - len * 1.6f, cy, cx - len * 1.15f, cy, refPaint)
            canvas.drawLine(cx + len * 1.15f, cy, cx + len * 1.6f, cy, refPaint)
            canvas.restore()
            // moving horizon line
            if (abs(diff) < 30f) {
                canvas.save()
                canvas.rotate(rollDeg, cx, cy)
                canvas.drawLine(cx - len, cy, cx + len, cy, levelPaint)
                canvas.restore()
            }
        }

        val age = SystemClock.uptimeMillis() - focusStart
        if (focusStart > 0 && age < 1200) {
            val t = age / 1200f
            focusPaint.alpha = ((1f - t) * 255).toInt()
            val rad = (44f - 10f * minOf(1f, t * 4f)) * dp
            canvas.drawCircle(focusX, focusY, rad, focusPaint)
            postInvalidateOnAnimation()
        }
    }
}
