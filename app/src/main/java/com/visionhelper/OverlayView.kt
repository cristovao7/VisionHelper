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
 * Vue de surimpression : cadre rouge + croix cyan sur chaque tete detectee,
 * plus un panneau de statistiques compact.
 * Toutes les coordonnees des boites sont en pixels ecran.
 */
class OverlayView(ctx: Context) : View(ctx) {

    data class Box(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val confidence: Float
    )

    private var boxes: List<Box> = emptyList()
    private var stats: DetectionStats = DetectionStats()

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = HEAD_COLOR
    }
    private val crossOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#CC0B0F14")
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
        color = CROSS_COLOR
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
            // Cadre rouge autour de la tete.
            boxRect.set(b.left, b.top, b.right, b.bottom)
            canvas.drawRoundRect(boxRect, 4f * density, 4f * density, boxPaint)

            // Croix cyan centree sur la tete (contour sombre pour le contraste).
            val cx = (b.left + b.right) / 2f
            val cy = (b.top + b.bottom) / 2f
            val boxW = (b.right - b.left).coerceAtLeast(1f)
            val boxH = (b.bottom - b.top).coerceAtLeast(1f)
            val arm = (minOf(boxW, boxH) * 0.30f).coerceIn(7f * density, 26f * density)
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crossOutlinePaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crossOutlinePaint)
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crossPaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crossPaint)

            // Etiquette de confiance.
            val label = "Tête " + (b.confidence * 100f).toInt() + "%"
            val textWidth = labelTextPaint.measureText(label)
            val chipWidth = textWidth + 8f * density
            var lx = b.left
            if (lx + chipWidth > screenRight) {
                lx = (screenRight - chipWidth).coerceAtLeast(offX)
            }
            var ly = b.top - labelHeight - 2f * density
            if (ly < offY) ly = b.top + 2f * density
            if (ly + labelHeight > screenBottom) ly = (b.bottom - labelHeight).coerceAtLeast(offY)
            labelBgPaint.color = Color.argb(230, Color.red(HEAD_COLOR), Color.green(HEAD_COLOR), Color.blue(HEAD_COLOR))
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
        private val CROSS_COLOR = Color.parseColor("#00E5FF")
    }
}
