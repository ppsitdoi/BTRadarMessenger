package com.btradar.messenger

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.*

class RadarView(c: Context) : View(c) {
    var devices: List<Dev> = emptyList()
    private var sweep = 0f
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x5500E5FF; strokeWidth = 2f }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 26f; textAlign = Paint.Align.CENTER }
    private val anim = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 3000; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { sweep = it.animatedValue as Float; invalidate() }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(cv: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = min(cx, cy) - 12f
        cv.drawColor(0xFF06121F.toInt())
        for (i in 1..4) cv.drawCircle(cx, cy, r * i / 4, ring)
        cv.drawLine(cx - r, cy, cx + r, cy, ring); cv.drawLine(cx, cy - r, cx, cy + r, ring)
        fill.shader = SweepGradient(cx, cy, intArrayOf(0x0000E5FF, 0x8800E5FF), floatArrayOf(0.75f, 1f))
        cv.save(); cv.rotate(sweep, cx, cy); cv.drawCircle(cx, cy, r, fill); cv.restore()
        fill.shader = null; fill.color = 0xFF00E5FF.toInt(); cv.drawCircle(cx, cy, 8f, fill)
        for (d in devices) {
            val ang = (abs(d.addr.hashCode()) % 360) * PI / 180
            val dist = ((-d.rssi - 30) / 70f).coerceIn(0.1f, 1f) * r   // stronger signal = closer
            val x = cx + (cos(ang) * dist).toFloat(); val y = cy + (sin(ang) * dist).toFloat()
            fill.color = if (d.connected) 0xFF00E676.toInt() else 0xFFFFC107.toInt()
            cv.drawCircle(x, y, 12f, fill)
            cv.drawText(d.label().take(12), x, y - 18f, txt)
        }
    }
}
