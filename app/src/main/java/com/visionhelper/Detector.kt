package com.visionhelper

import android.content.Context
import android.graphics.Bitmap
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
    private val confidenceThreshold = 0.45f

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
            val shape = interpreter.getOutputTensor(0).shape()
            Toast.makeText(ctx, "Modèle OK. Sortie: [${shape[0]},${shape[1]},${shape[2]}]", Toast.LENGTH_LONG).show()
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

        val output = Array(1) { Array(numChannels) { FloatArray(numAnchors) } }
        interpreter.run(input, output)

        val results = mutableListOf<HeadBox>()
        val ow = bmp.width.toFloat()
        val oh = bmp.height.toFloat()
        var aboveThreshold = 0

        for (i in 0 until numAnchors) {
            val conf = output[0][headClassIndex][i]
            if (conf < confidenceThreshold) continue
            aboveThreshold++

            val cx = output[0][0][i] * ow
            val cy = output[0][1][i] * oh
            val w = output[0][2][i] * ow
            val h = output[0][3][i] * oh

            results.add(HeadBox(cx - w / 2, cy - h / 2, w, h, conf))
        }

        if (aboveThreshold > 0) {
            ctx.mainToast(">${confidenceThreshold} conf: $aboveThreshold ancres, ${results.size} après NMS")
        }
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
