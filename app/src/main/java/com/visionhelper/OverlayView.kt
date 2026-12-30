package com.visionhelper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class OverlayView(ctx: Context) : View(ctx) {

    private var heads: List<HeadBox> = emptyList()
    private var srcW = 1
    private var srcH = 1

    private val boxPaint = Paint().apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }
    private val labelPaint = Paint().apply {
        color = Color.YELLOW
        textSize = 28f
        isAntiAlias = true
    }
    private val crossPaint = Paint().apply {
        color = Color.CYAN
        style = Paint.Style.STROKE
        strokeWidth = 3f
        isAntiAlias = true
    }

    fun setHeads(list: List<HeadBox>, w: Int, h: Int) {
        heads = list
        srcW = w
        srcH = h
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (heads.isEmpty() || srcW <= 0 || srcH <= 0) return

        val sx = width.toFloat() / srcW
        val sy = height.toFloat() / srcH

        for (h in heads) {
            val l = h.x * sx
            val t = h.y * sy
            val r = (h.x + h.w) * sx
            val b = (h.y + h.h) * sy
            canvas.drawRect(l, t, r, b, boxPaint)
            canvas.drawText("%.2f".format(h.conf), l, t - 6f, labelPaint)
            val cx = (l + r) / 2
            val cy = (t + b) / 2
            canvas.drawLine(cx - 12, cy, cx + 12, cy, crossPaint)
            canvas.drawLine(cx, cy - 12, cx, cy + 12, crossPaint)
        }
    }
}
