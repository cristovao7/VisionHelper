package com.visionhelper

import android.content.Context
import android.media.Image
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Moteur d'inference du modele fps_player_detector_yolo26n_320.tflite.
 *
 * Caracteristiques verifiees dans le fichier TFLite fourni :
 *  - entree  : [1, 3, 320, 320] FLOAT32, valeurs 0..1, layout NCHW (R, G, B)
 *  - sortie  : [1, 13, 2100] FLOAT32
 *              canaux 0..3  = cx, cy, w, h normalises 0..1 (format centre)
 *              canaux 4..12 = probabilites des 9 classes (deja passees par sigmoid)
 *  - classes : 0 ADS, 1 car, 2 crosshair, 3 gun, 4 head, 5 nameplate,
 *              6 parachute, 7 person, 8 wounded
 *  - pas de NMS integre : le post-traitement applique un NMS par classe.
 *
 * Les boites sont produites dans l'espace d'entree letterboxe 320x320 ;
 * FrameResult fournit l'echelle et les marges pour revenir aux coordonnees ecran.
 */
class Detector(ctx: Context, useGpu: Boolean) {

    companion object {
        const val MODEL_ASSET = "fps_player_detector_yolo26n_320.tflite"
        const val INPUT_SIZE = 320
        const val NUM_ANCHORS = 2100
        const val NUM_CHANNELS = 13
        const val NUM_CLASSES = 9
        const val CLASS_HEAD = 4
        const val CLASS_PERSON = 7
        const val NMS_IOU_THRESHOLD = 0.45f
        private const val LETTERBOX_PAD = 114f / 255f
        private const val MAX_DETECTIONS_PER_CLASS = 50
        private const val CPU_THREADS = 4
    }

    data class Detection(
        val cx: Float,
        val cy: Float,
        val w: Float,
        val h: Float,
        val conf: Float,
        val classId: Int
    )

    data class FrameResult(
        val detections: List<Detection>,
        val scale: Float,
        val padX: Int,
        val padY: Int
    )

    /** Nom du moteur reellement utilise (peut changer si repli CPU en cours de route). */
    @Volatile
    var acceleratorName: String = "CPU ($CPU_THREADS threads)"
        private set

    private val modelFile: File
    private var interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null

    // Buffers reutilises a chaque image (aucune allocation par frame).
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    private val output: Array<Array<FloatArray>> =
        Array(1) { Array(NUM_CHANNELS) { FloatArray(NUM_ANCHORS) } }

    init {
        modelFile = ensureModelFile(ctx.applicationContext)
        interpreter = if (useGpu) {
            createGpuInterpreter() ?: createCpuInterpreter()
        } else {
            createCpuInterpreter()
        }
    }

    /**
     * Copie l'asset dans le cache (TFLite attend un File ou un ByteBuffer).
     * La copie est refaite si le fichier manque ou si sa taille differe de l'asset.
     */
    private fun ensureModelFile(ctx: Context): File {
        val file = File(ctx.cacheDir, MODEL_ASSET)
        var assetLength = -1L
        try {
            ctx.assets.openFd(MODEL_ASSET).use { afd -> assetLength = afd.length }
        } catch (_: Throwable) {
            // Asset compresse ou openFd indisponible : on se rabat sur la taille du cache.
        }
        val valid = file.exists() && file.length() > 0L &&
            (assetLength < 0L || file.length() == assetLength)
        if (!valid) {
            val tmp = File(ctx.cacheDir, "$MODEL_ASSET.tmp")
            ctx.assets.open(MODEL_ASSET).use { input ->
                FileOutputStream(tmp).use { out -> input.copyTo(out) }
            }
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                FileOutputStream(file).use { out ->
                    tmp.inputStream().use { input -> input.copyTo(out) }
                }
                tmp.delete()
            }
        }
        return file
    }

    private fun createCpuInterpreter(): Interpreter = Interpreter(
        modelFile,
        Interpreter.Options().apply { setNumThreads(CPU_THREADS) }
    )

    /**
     * Cree un interpreteur avec le delegue GPU puis effectue une inference de test.
     * Le delegue GPU peut refuser l'entree NCHW : dans ce cas on libere tout et
     * l'appelant se replie sur le CPU.
     */
    private fun createGpuInterpreter(): Interpreter? {
        var delegate: GpuDelegate? = null
        var interp: Interpreter? = null
        try {
            delegate = GpuDelegate()
            interp = Interpreter(
                modelFile,
                Interpreter.Options().apply { addDelegate(delegate) }
            )
            inputBuffer.rewind()
            val totalFloats = INPUT_SIZE * INPUT_SIZE * 3
            for (i in 0 until totalFloats) inputBuffer.putFloat(0.5f)
            inputBuffer.rewind()
            interp.run(inputBuffer, output)
            inputBuffer.rewind()
            gpuDelegate = delegate
            acceleratorName = "GPU (delegue TFLite)"
            return interp
        } catch (_: Throwable) {
            try { interp?.close() } catch (_: Throwable) {}
            try { delegate?.close() } catch (_: Throwable) {}
            return null
        }
    }

    /** Repli CPU si le GPU echoue pendant une inference reelle. */
    private fun switchToCpu() {
        try { interpreter.close() } catch (_: Throwable) {}
        try { gpuDelegate?.close() } catch (_: Throwable) {}
        gpuDelegate = null
        interpreter = createCpuInterpreter()
        acceleratorName = "CPU ($CPU_THREADS threads, repli GPU)"
    }

    /**
     * Preprocessing (letterbox 114, NCHW, 0..1) + inference + post-traitement.
     * A appeler uniquement depuis le thread worker (un seul appel a la fois).
     */
    fun detect(img: Image, threshold: Float): FrameResult {
        val w = img.width
        val h = img.height
        val plane = img.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val size = INPUT_SIZE
        val scale = min(size.toFloat() / w, size.toFloat() / h)
        val newW = (w * scale).roundToInt().coerceIn(1, size)
        val newH = (h * scale).roundToInt().coerceIn(1, size)
        val padX = (size - newW) / 2
        val padY = (size - newH) / 2

        val planeSize = size * size
        inputBuffer.rewind()
        val totalFloats = planeSize * 3
        for (i in 0 until totalFloats) inputBuffer.putFloat(LETTERBOX_PAD)
        inputBuffer.rewind()

        for (oy in 0 until newH) {
            val sy = ((oy + 0.5f) / scale).toInt().coerceIn(0, h - 1)
            val rowBase = sy * rowStride
            val outRow = (oy + padY) * size + padX
            for (ox in 0 until newW) {
                val sx = ((ox + 0.5f) / scale).toInt().coerceIn(0, w - 1)
                val pos = rowBase + sx * pixelStride
                val r = (buffer.get(pos).toInt() and 0xFF) / 255f
                val g = (buffer.get(pos + 1).toInt() and 0xFF) / 255f
                val b = (buffer.get(pos + 2).toInt() and 0xFF) / 255f
                val idx = outRow + ox
                inputBuffer.putFloat(idx, r)
                inputBuffer.putFloat(planeSize + idx, g)
                inputBuffer.putFloat(2 * planeSize + idx, b)
            }
        }
        inputBuffer.rewind()

        try {
            interpreter.run(inputBuffer, output)
        } catch (t: Throwable) {
            if (gpuDelegate == null) throw t
            // Le delegue GPU a echoue en cours de capture : on repasse sur CPU.
            switchToCpu()
            inputBuffer.rewind()
            interpreter.run(inputBuffer, output)
        }

        val out = output[0]
        val candidates = ArrayList<Detection>()
        // Les canaux de classes sont des sigmoides independants : on evalue
        // separement head (canal 8) et person (canal 11).
        for (classId in intArrayOf(CLASS_HEAD, CLASS_PERSON)) {
            val scores = out[4 + classId]
            for (i in 0 until NUM_ANCHORS) {
                val conf = scores[i]
                if (conf < threshold) continue
                val bw = out[2][i]
                val bh = out[3][i]
                if (bw <= 0f || bh <= 0f) continue
                candidates.add(
                    Detection(out[0][i], out[1][i], bw, bh, conf, classId)
                )
            }
        }
        return FrameResult(nms(candidates, NMS_IOU_THRESHOLD), scale, padX, padY)
    }

    private fun nms(boxes: List<Detection>, iouThresh: Float): List<Detection> {
        val sorted = boxes.sortedByDescending { it.conf }
        val kept = ArrayList<Detection>()
        val perClass = IntArray(NUM_CLASSES)
        for (b in sorted) {
            if (perClass[b.classId] >= MAX_DETECTIONS_PER_CLASS) continue
            var skip = false
            for (k in kept) {
                if (k.classId == b.classId && iou(b, k) > iouThresh) {
                    skip = true
                    break
                }
            }
            if (!skip) {
                kept.add(b)
                perClass[b.classId]++
            }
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

    fun close() {
        try { interpreter.close() } catch (_: Throwable) {}
        try { gpuDelegate?.close() } catch (_: Throwable) {}
        gpuDelegate = null
    }
}
