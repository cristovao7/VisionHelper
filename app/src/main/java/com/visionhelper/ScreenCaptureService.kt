package com.visionhelper

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "VisionHelper"
        private const val FRAME_INTERVAL_MS = 50L
    }

    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private var lastFrameTime = 0L
    private var screenW = 0
    private var screenH = 0

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("VisionHelperWorker").also { it.start() }
        workerHandler = Handler(workerThread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, buildNotification())

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = intent?.getParcelableExtra("data")
        if (resultCode != Activity.RESULT_OK || data == null) {
            Log.w(TAG, "MediaProjection refusee (resultCode=$resultCode)")
            stopSelf()
            return START_NOT_STICKY
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data)
        if (mp == null) {
            Log.e(TAG, "getMediaProjection a retourne null")
            stopSelf()
            return START_NOT_STICKY
        }
        projection = mp

        val dm = resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        val dpi = dm.densityDpi

        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG, "Projection arretee par le systeme")
                releaseDisplay()
                stopSelf()
            }
        }, mainHandler)

        vDisplay = mp.createVirtualDisplay(
            "VisionHelper",
            screenW, screenH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, workerHandler
        )
        if (vDisplay == null) {
            Log.e(TAG, "createVirtualDisplay a echoue")
            stopProjection()
            stopSelf()
            return START_NOT_STICKY
        }

        // Chargement du modele et inference sur le thread worker (pas sur l'UI).
        workerHandler?.post {
            try {
                val det = Detector(applicationContext)
                reader.setOnImageAvailableListener({ r -> onImageAvailable(r, det) }, workerHandler)
            } catch (t: Throwable) {
                Log.e(TAG, "Chargement du modele impossible", t)
                mainHandler.post { stopSelf() }
            }
        }

        return START_STICKY
    }

    private fun onImageAvailable(reader: ImageReader, det: Detector) {
        val now = System.currentTimeMillis()
        if (now - lastFrameTime < FRAME_INTERVAL_MS) {
            reader.acquireLatestImage()?.close()
            return
        }
        lastFrameTime = now

        val img = reader.acquireLatestImage() ?: return
        try {
            val heads = detectHeads(img, det)
            OverlayService.current?.updateHeads(heads, screenW, screenH)
        } catch (t: Throwable) {
            Log.e(TAG, "Erreur traitement frame", t)
        } finally {
            img.close()
        }
    }

    /**
     * Construit directement l'entree 320x320 (letterbox gris 114, NCHW, 0..1)
     * a partir du buffer RGBA de l'ImageReader, puis lance la detection et
     * remappe les boites vers les coordonnees ecran.
     */
    private fun detectHeads(img: Image, det: Detector): List<HeadBox> {
        val w = img.width
        val h = img.height
        val plane = img.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val size = Detector.INPUT_SIZE
        val scale = min(size.toFloat() / w, size.toFloat() / h)
        val newW = (w * scale).roundToInt().coerceIn(1, size)
        val newH = (h * scale).roundToInt().coerceIn(1, size)
        val padX = (size - newW) / 2
        val padY = (size - newH) / 2

        val planeSize = size * size
        val input = ByteBuffer.allocateDirect(planeSize * 3 * 4)
            .order(ByteOrder.nativeOrder())

        // Fond gris du letterbox (114/255) pour les 3 plans.
        val pad = 114f / 255f
        for (i in 0 until planeSize * 3) input.putFloat(pad)
        input.rewind()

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
                input.putFloat(idx, r)
                input.putFloat(planeSize + idx, g)
                input.putFloat(2 * planeSize + idx, b)
            }
        }
        input.rewind()

        val detections = det.detect(input)
        if (detections.isEmpty()) return emptyList()

        val result = ArrayList<HeadBox>(detections.size)
        for (d in detections) {
            val lx = d.cx * size
            val ly = d.cy * size
            val lw = d.w * size
            val lh = d.h * size
            val cx = (lx - padX) / scale
            val cy = (ly - padY) / scale
            val bw = lw / scale
            val bh = lh / scale
            if (cx < 0f || cy < 0f || cx > w || cy > h) continue
            result.add(HeadBox(cx - bw / 2f, cy - bh / 2f, bw, bh, d.conf))
        }
        return result
    }

    private fun releaseDisplay() {
        try { vDisplay?.release() } catch (_: Throwable) {}
        vDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
    }

    private fun stopProjection() {
        releaseDisplay()
        val p = projection
        projection = null
        try { p?.stop() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        stopProjection()
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val chId = "vision_helper_ch"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(chId, "VisionHelper", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, chId)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)

        return builder.setContentTitle("VisionHelper")
            .setContentText("Capture active")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
    }
}
