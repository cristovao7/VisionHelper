package com.visionhelper

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.widget.Toast
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Detector(ctx: Context) {

    private val ctx = ctx
    private val interpreter: Interpreter
    private val inputSize = 320
    private val numAnchors = 2100
    private val numChannels = 13
    private val headClassIndex = 4
    private val confidenceThreshold = 0.05f
    // true si sortie est [1, anchors, channels], false si [1, channels, anchors]
    private val outputIsAnchorsFirst: Boolean

    init {
        try {
            val modelFile = File(ctx.cacheDir, "head_yolov8n.tflite")
            ctx.assets.open("head_yolov8n.tflite").use { input ->
                FileOutputStream(modelFile).use { output ->
                    input.copyTo(output)
                }
            }
            val opts = Interpreter.Options().apply { setNumThreads(4) }
            interpreter = Interpreter(modelFile, opts)
            val inShape = interpreter.getInputTensor(0).shape()
            val outShape = interpreter.getOutputTensor(0).shape()
            Log.d("VisionHelper", "IN=${inShape.joinToString(",")} OUT=${outShape.joinToString(",")}")
            // shape: [1, 13, 2100] ou [1, 2100, 13]
            outputIsAnchorsFirst = (outShape[1] == numAnchors && outShape[2] == numChannels)
            Toast.makeText(ctx, "Modèle OK. Sortie: [${outShape[0]},${outShape[1]},${outShape[2]}] anchorsFirst=$outputIsAnchorsFirst", Toast.LENGTH_LONG).show()
        } catch (e: Throwable) {
            Toast.makeText(ctx, "Erreur chargement modèle: ${e.message}", Toast.LENGTH_LONG).show()
            throw e
        }
    }

    fun detect(bmp: Bitmap): List<HeadBox> {
        val scaled = Bitmap.createScaledBitmap(bmp, inputSize, inputSize, true)
        val input = ByteBuffer.allocateDirect(1 * inputSize * inputSize * 3 * 4)
            .order(ByteOrder.nativeOrder())

        val pixels = IntArray(inputSize * inputSize)
        scaled.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        for (px in pixels) {
            val r = ((px shr 16) and 0xFF) / 255f
            val g = ((px shr 8) and 0xFF) / 255f
            val b = (px and 0xFF) / 255f
            input.putFloat(r); input.putFloat(g); input.putFloat(b)
        }
        input.rewind()

        // Allouer selon le format détecté
        val output = if (outputIsAnchorsFirst) {
            // [1, anchors, channels]
            Array(1) { Array(numAnchors) { FloatArray(numChannels) } }
        } else {
            // [1, channels, anchors]
            Array(1) { Array(numChannels) { FloatArray(numAnchors) } }
        }
        interpreter.run(input, output)

        // Log des 9 premiers scores
        val first = output[0]
        val scores9 = if (outputIsAnchorsFirst) {
            (0 until (9 minOf numAnchors)).map { first[it][headClassIndex] }
        } else {
            (0 until (9 minOf numAnchors)).map { first[headClassIndex][it] }
        }
        Log.d("VisionHelper", "scores[0..8]=${scores9.joinToString(",") { "%.3f".format(it) }}")
        ctx.mainToast("Scores: ${scores9.joinToString(",") { "%.2f".format(it) }}")

        val results = mutableListOf<HeadBox>()
        val ow = bmp.width.toFloat()
        val oh = bmp.height.toFloat()
        var aboveThreshold = 0

        for (i in 0 until numAnchors) {
            val conf: Float
            val cx: Float
            val cy: Float
            val w: Float
            val h: Float
            if (outputIsAnchorsFirst) {
                // output[0][i] = [cx, cy, w, h, conf_head, ...]
                conf = output[0][i][headClassIndex]
                cx = output[0][i][0] * ow
                cy = output[0][i][1] * oh
                w = output[0][i][2] * ow
                h = output[0][i][3] * oh
            } else {
                // output[0][c][i]
                conf = output[0][headClassIndex][i]
                cx = output[0][0][i] * ow
                cy = output[0][1][i] * oh
                w = output[0][2][i] * ow
                h = output[0][3][i] * oh
            }
            if (conf < confidenceThreshold) continue
            aboveThreshold++

            results.add(HeadBox(cx - w / 2, cy - h / 2, w, h, conf))
        }

        // Diagnostic toujours affiché
        val v0 = first[0][0]
        val v1 = first[1][0]
        val v2 = first[2][0]
        val v3 = first[3][0]
        val v4 = first[4][0]
        val maxConf = (0 until numAnchors).map { first[4][it] }.maxOrNull() ?: 0f

        if (aboveThreshold > 0) {
            ctx.mainToast(">${confidenceThreshold} conf: $aboveThreshold ancres, ${results.size} après NMS")
        }
        ctx.mainToast("Diag ancre0: [${"%.3f".format(v0)},${"%.3f".format(v1)},${"%.3f".format(v2)},${"%.3f".format(v3)},${"%.3f".format(v4)}] maxConf=${"%.3f".format(maxConf)}")
        return nms(results, 0.45f)
    }

    private fun nms(boxes: List<HeadBox>, iouThresh: Float): List<HeadBox> {
        val sorted = boxes.sortedByDescending { it.conf }
        val kept = mutableListOf<HeadBox>()
        for (b in sorted) {
            var skip = false
            for (k in kept) {
                if (iou(b, k) > iouThresh) { skip = true; break }
            }
            if (!skip) kept.add(b)
        }
        return kept
    }

    private fun iou(a: HeadBox, b: HeadBox): Float {
        val x1 = maxOf(a.x, b.x)
        val y1 = maxOf(a.y, b.y)
        val x2 = minOf(a.x + a.w, b.x + b.w)
        val y2 = minOf(a.y + a.h, b.y + b.h)
        val iw = maxOf(0f, x2 - x1)
        val ih = maxOf(0f, y2 - y1)
        val inter = iw * ih
        val ua = a.w * a.h + b.w * b.h - inter
        return if (ua <= 0f) 0f else inter / ua
    }
}

private fun Context.mainToast(msg: String) {
    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
