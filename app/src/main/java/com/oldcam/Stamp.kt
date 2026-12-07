package com.oldcam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.util.Calendar
import java.util.Locale

/** Draws the burned-in camcorder date (time line + date line, bottom right). */
object Stamp {

    /** Text that changes when the stamp must be redrawn. */
    fun key(is24h: Boolean): String {
        val c = Calendar.getInstance()
        return camTime(c, is24h) + "|" + camDate(c)
    }

    fun render(w: Int, h: Int, is24h: Boolean): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Calendar.getInstance()
        drawCamcorder(Canvas(bmp), w, h, camTime(c, is24h), camDate(c))
        return bmp
    }

    private fun camTime(c: Calendar, is24h: Boolean): String {
        val m = c.get(Calendar.MINUTE)
        val s = c.get(Calendar.SECOND)
        return if (is24h) {
            String.format(Locale.US, "%2d:%02d:%02d", c.get(Calendar.HOUR_OF_DAY), m, s)
        } else {
            var hr = c.get(Calendar.HOUR)
            if (hr == 0) hr = 12
            val ap = if (c.get(Calendar.AM_PM) == Calendar.AM) "AM" else "PM"
            String.format(Locale.US, "%s %2d:%02d:%02d", ap, hr, m, s)
        }
    }

    private val MONTHS = arrayOf("JAN.", "FEB.", "MAR.", "APR.", "MAY", "JUN.", "JUL.", "AUG.", "SEP.", "OCT.", "NOV.", "DEC.")

    private fun camDate(c: Calendar): String =
        String.format(Locale.US, "%s %d %d", MONTHS[c.get(Calendar.MONTH)], c.get(Calendar.DAY_OF_MONTH), c.get(Calendar.YEAR))

    private fun drawCamcorder(canvas: Canvas, w: Int, h: Int, time: String, date: String) {
        val base = minOf(w, h).toFloat()
        val size = base * 0.062f
        val margin = base * 0.065f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = size
            color = Color.WHITE
            textAlign = Paint.Align.RIGHT
        }
        val stroke = Paint(fill).apply {
            style = Paint.Style.STROKE
            strokeWidth = size * 0.14f
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(220, 0, 0, 0)
        }
        val x = w - margin
        val yDate = h - margin
        val yTime = yDate - size * 1.25f
        for ((txt, y) in listOf(time to yTime, date to yDate)) {
            canvas.drawText(txt, x, y, stroke)
            canvas.drawText(txt, x, y, fill)
        }
    }
}
