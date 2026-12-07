package com.oldcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/** Settings button: three slider lines with knobs. */
class SettingsIconView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(140, 30, 30, 30) }

    init { isClickable = true }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        c.drawCircle(cx, cy, s / 2f, bg)
        p.alpha = if (isPressed) 150 else 255
        p.strokeWidth = s * 0.05f
        val half = s * 0.22f
        val knobs = floatArrayOf(0.3f, 0.7f, 0.45f)
        for (i in 0..2) {
            val y = cy + (i - 1) * s * 0.17f
            c.drawLine(cx - half, y, cx + half, y, p)
            c.drawCircle(cx - half + 2 * half * knobs[i], y, s * 0.065f, p)
        }
    }
}

/** Big round shutter: white ring with a white disc. */
class ShutterView(ctx: Context) : View(ctx) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    init { isClickable = true }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f
        ring.strokeWidth = r * 0.07f
        c.drawCircle(cx, cy, r * 0.92f, ring)
        fill.color = Color.WHITE
        if (isPressed) fill.alpha = 170
        c.drawCircle(cx, cy, if (isPressed) r * 0.68f else r * 0.76f, fill)
    }
}
