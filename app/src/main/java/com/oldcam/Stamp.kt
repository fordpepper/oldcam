package com.oldcam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

/** What the burned-in stamp shows. [coords] is null when hidden or when there is no location fix. */
data class StampOpts(val is24h: Boolean, val time: Boolean, val date: Boolean, val coords: String?)

/** Draws the burned-in camcorder stamp (coordinates / time / date lines, bottom right). */
object Stamp {

    /** "N47.0707 E15.4395" (about 10 m precision). */
    fun coords(lat: Double, lon: Double): String =
        String.format(Locale.US, "%s%.4f %s%.4f", if (lat >= 0) "N" else "S", abs(lat), if (lon >= 0) "E" else "W", abs(lon))

    private fun lines(o: StampOpts): List<String> {
        val c = Calendar.getInstance()
        val l = ArrayList<String>(3)
        o.coords?.let { l.add(it) }
        if (o.time) l.add(camTime(c, o.is24h))
        if (o.date) l.add(camDate(c))
        return l
    }

    /** Text that changes when the stamp must be redrawn. */
    fun key(o: StampOpts): String = lines(o).joinToString("|")

    fun render(w: Int, h: Int, o: StampOpts): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        drawCamcorder(Canvas(bmp), w, h, lines(o))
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

    private fun drawCamcorder(canvas: Canvas, w: Int, h: Int, lines: List<String>) {
        if (lines.isEmpty()) return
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
        var y = h - margin
        for (txt in lines.asReversed()) {
            canvas.drawText(txt, x, y, stroke)
            canvas.drawText(txt, x, y, fill)
            y -= size * 1.25f
        }
    }
}
