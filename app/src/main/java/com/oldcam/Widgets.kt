package com.oldcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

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
