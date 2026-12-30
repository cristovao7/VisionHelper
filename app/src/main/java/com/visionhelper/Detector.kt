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
    private val confidenceThreshold = 0.05f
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
            val outShape = interpreter.getOutputTensor(0).shape()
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

        val output = if (outputIsAnchorsFirst) {
            Array(1) { Array(numAnchors) { FloatArray(numChannels) } }
        } else {
            Array(1) { Array(numChannels) { FloatArray(numAnchors) } }
        }
        interpreter.run(input, output)

        // DIAGNOSTIC : crash intentionnel pour révéler la forme réelle du tenseur
        val shape = interpreter.getOutputTensor(0).shape()
        throw RuntimeException("OUT_SHAPE=" + shape.joinToString(","))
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
