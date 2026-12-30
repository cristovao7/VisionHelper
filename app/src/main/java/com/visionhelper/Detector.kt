package com.visionhelper

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

class Detector(ctx: Context) {

    companion object {
        const val INPUT_SIZE = 320
        const val NUM_ANCHORS = 2100
        const val NUM_CHANNELS = 13

        // Modele fps_player_detector_yolo26n_320.tflite (Ultralytics YOLO26n, 320 px).
        // Classes : 0 ADS, 1 car, 2 crosshair, 3 gun, 4 head, 5 nameplate,
        //           6 parachute, 7 person, 8 wounded.
        // Sortie [1, 13, 2100] : canaux 0..3 = cx, cy, w, h normalises 0..1,
        // canaux 4..12 = probabilites des 9 classes (deja passees par sigmoid).
        const val HEAD_CLASS = 4
        const val HEAD_CHANNEL = 4 + HEAD_CLASS // canal 8
        const val CONFIDENCE_THRESHOLD = 0.30f
        const val NMS_IOU_THRESHOLD = 0.45f
    }

    /** Boite normalisee 0..1 dans l'espace d'entree 320x320 (cx, cy = centre). */
    data class Detection(val cx: Float, val cy: Float, val w: Float, val h: Float, val conf: Float)

    private val interpreter: Interpreter

    init {
        val modelFile = File(ctx.cacheDir, "head_yolov8n.tflite")
        if (!modelFile.exists() || modelFile.length() == 0L) {
            ctx.assets.open("head_yolov8n.tflite").use { input ->
                FileOutputStream(modelFile).use { output ->
                    input.copyTo(output)
                }
            }
        }
        val opts = Interpreter.Options().apply { setNumThreads(4) }
        interpreter = Interpreter(modelFile, opts)
    }

    /**
     * @param input ByteBuffer direct (ordre natif), 1*3*320*320 float32,
     * layout NCHW (plan R, plan G, plan B), valeurs 0..1.
     * @return boites "head" apres NMS, en coordonnees normalisees 0..1.
     */
    fun detect(input: ByteBuffer): List<Detection> {
        input.rewind()
        val output = Array(1) { Array(NUM_CHANNELS) { FloatArray(NUM_ANCHORS) } }
        interpreter.run(input, output)

        val scores = output[0][HEAD_CHANNEL]
        val cxArr = output[0][0]
        val cyArr = output[0][1]
        val wArr = output[0][2]
        val hArr = output[0][3]

        val candidates = ArrayList<Detection>()
        for (i in 0 until NUM_ANCHORS) {
            val conf = scores[i]
            if (conf < CONFIDENCE_THRESHOLD) continue
            candidates.add(Detection(cxArr[i], cyArr[i], wArr[i], hArr[i], conf))
        }
        return nms(candidates, NMS_IOU_THRESHOLD)
    }

    private fun nms(boxes: List<Detection>, iouThresh: Float): List<Detection> {
        val sorted = boxes.sortedByDescending { it.conf }
        val kept = ArrayList<Detection>()
        for (b in sorted) {
            var skip = false
            for (k in kept) {
                if (iou(b, k) > iouThresh) {
                    skip = true
                    break
                }
            }
            if (!skip) kept.add(b)
        }
        return kept
    }

    private fun iou(a: Detection, b: Detection): Float {
        val ax1 = a.cx - a.w / 2f
        val ay1 = a.cy - a.h / 2f
        val ax2 = a.cx + a.w / 2f
        val ay2 = a.cy + a.h / 2f
        val bx1 = b.cx - b.w / 2f
        val by1 = b.cy - b.h / 2f
        val bx2 = b.cx + b.w / 2f
        val by2 = b.cy + b.h / 2f
        val x1 = maxOf(ax1, bx1)
        val y1 = maxOf(ay1, by1)
        val x2 = minOf(ax2, bx2)
        val y2 = minOf(ay2, by2)
        val iw = maxOf(0f, x2 - x1)
        val ih = maxOf(0f, y2 - y1)
        val inter = iw * ih
        val ua = a.w * a.h + b.w * b.h - inter
        return if (ua <= 0f) 0f else inter / ua
    }
}
