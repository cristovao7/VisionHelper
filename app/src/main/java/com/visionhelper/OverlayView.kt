package com.visionhelper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import java.util.Locale

/**
 * Vue de surimpression : boites de detection + panneau de statistiques compact.
 * Toutes les coordonnees des boites sont en pixels ecran.
 */
class OverlayView(ctx: Context) : View(ctx) {

    data class Box(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val confidence: Float,
        val isHead: Boolean
    )

    private var boxes: List<Box> = emptyList()
    private var stats: DetectionStats = DetectionStats()

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        color = Color.BLACK
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val panelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D90E1116")
        style = Paint.Style.FILL
    }
    private val panelStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#554F8CFF")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B8C2D1")
        textSize = 11f * scaledDensity
    }
    private val boxRect = RectF()
    private val labelRect = RectF()
    private val panelRect = RectF()
    private val screenLocation = IntArray(2)

    fun setData(newBoxes: List<Box>, newStats: DetectionStats) {
        boxes = newBoxes
        stats = newStats
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Les boites sont exprimees en coordonnees ecran : on compense un
        // eventuel decalage de la fenetre (encoche, barres systeme).
        getLocationOnScreen(screenLocation)
        val offX = screenLocation[0].toFloat()
        val offY = screenLocation[1].toFloat()
        val screenRight = offX + width
        val screenBottom = offY + height

        val labelHeight = labelTextPaint.textSize + 4f * density
        val save = canvas.save()
        canvas.translate(-offX, -offY)
        for (b in boxes) {
            val color = if (b.isHead) HEAD_COLOR else PERSON_COLOR
            boxPaint.color = color
            boxRect.set(b.left, b.top, b.right, b.bottom)
            canvas.drawRoundRect(boxRect, 4f * density, 4f * density, boxPaint)

            val label = (if (b.isHead) "Tête " else "Joueur ") +
                (b.confidence * 100f).toInt() + "%"
            val textWidth = labelTextPaint.measureText(label)
            val chipWidth = textWidth + 8f * density
            var lx = b.left
            if (lx + chipWidth > screenRight) {
                lx = (screenRight - chipWidth).coerceAtLeast(offX)
            }
            var ly = b.top - labelHeight - 2f * density
            if (ly < offY) ly = b.top + 2f * density
            if (ly + labelHeight > screenBottom) ly = (b.bottom - labelHeight).coerceAtLeast(offY)
            labelBgPaint.color = Color.argb(230, Color.red(color), Color.green(color), Color.blue(color))
            labelRect.set(lx, ly, lx + chipWidth, ly + labelHeight)
            canvas.drawRoundRect(labelRect, 3f * density, 3f * density, labelBgPaint)
            canvas.drawText(label, lx + 4f * density, ly + labelHeight - 4f * density, labelTextPaint)
        }
        canvas.restoreToCount(save)

        // Panneau de statistiques (haut gauche, sous la barre d'etat).
        val fpsText = String.format(Locale.US, "%.1f", stats.fps)
        val conf = (stats.maxConfidence * 100f).toInt()
        val ms = String.format(Locale.US, "%.0f", stats.inferenceMs)
        val engine = if (stats.accelerator.startsWith("GPU")) "GPU" else "CPU"
        val line1 = "VisionHelper  ·  $fpsText FPS"
        val line2 = "Têtes ${stats.heads}  ·  Joueurs ${stats.persons}  ·  Conf. $conf%"
        val line3 = "Inférence $ms ms  ·  $engine  ·  ${stats.frames} img"

        val contentWidth = maxOf(
            titlePaint.measureText(line1),
            textPaint.measureText(line2),
            textPaint.measureText(line3)
        )
        val padH = 12f * density
        val margin = 12f * density
        val top = 36f * density
        val panelW = contentWidth + padH * 2f
        val panelH = 68f * density
        panelRect.set(margin, top, margin + panelW, top + panelH)
        canvas.drawRoundRect(panelRect, 14f * density, 14f * density, panelBgPaint)
        canvas.drawRoundRect(panelRect, 14f * density, 14f * density, panelStrokePaint)

        val tx = margin + padH
        var ty = top + 20f * density
        canvas.drawText(line1, tx, ty, titlePaint)
        ty += 17f * density
        canvas.drawText(line2, tx, ty, textPaint)
        ty += 15f * density
        canvas.drawText(line3, tx, ty, textPaint)
    }

    companion object {
        private val HEAD_COLOR = Color.parseColor("#FF5A5F")
        private val PERSON_COLOR = Color.parseColor("#22D3A6")
    }
}
