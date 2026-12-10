package com.everythose.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/** The storage ring on the home card: a thin circle, filled clockwise, with the percentage inside. */
class RingView(context: Context) : View(context) {
    var progress = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var label = ""
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 7 * d; color = context.getColor(R.color.card_track)
    }
    private val arc = Paint(track).apply { color = context.getColor(R.color.on_card); strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 18 * resources.displayMetrics.scaledDensity
        color = context.getColor(R.color.on_card)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        val pad = track.strokeWidth / 2
        box.set(pad, pad, width - pad, height - pad)
        canvas.drawArc(box, 0f, 360f, false, track)
        if (progress > 0f) canvas.drawArc(box, -90f, 360f * progress, false, arc)
        canvas.drawText(label, width / 2f, height / 2f - (text.descent() + text.ascent()) / 2, text)
    }
}

/** A thin rounded bar, filled to [fraction]. */
class BarView(context: Context) : View(context) {
    var fraction = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.card_track) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.on_card) }
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        box.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(box, r, r, track)
        if (fraction > 0f) {
            // Keep tiny but non-zero amounts visible as a dot.
            box.right = maxOf(height.toFloat(), width * fraction)
            canvas.drawRoundRect(box, r, r, fill)
        }
    }
}
