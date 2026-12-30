package com.visionhelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics

class ScreenCaptureService : Service() {

    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val handler = Handler(Looper.getMainLooper())

    private var detector: Detector? = null
    private var lastFrameTime = 0L
    private val FRAME_INTERVAL_MS = 50L

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, buildNotification())

        val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        val data: Intent? = intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(resultCode, data)

        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val dpi = dm.densityDpi

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)

        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                vDisplay?.release()
                imageReader?.close()
            }
        }, handler)

        vDisplay = projection?.createVirtualDisplay(
            "VisionHelper",
            w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, handler
        )

        detector = Detector(this)

        imageReader?.setOnImageAvailableListener({ reader ->
            val now = System.currentTimeMillis()
            if (now - lastFrameTime < FRAME_INTERVAL_MS) {
                reader.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            lastFrameTime = now

            val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = img.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride

                // Reconstitution d'un Bitmap ARGB_8888 depuis le buffer RGBA_8888,
                // en respectant les strides (rowStride / pixelStride) de l'ImageReader.
                val bmp = Bitmap.createBitmap(img.width, img.height, Bitmap.Config.ARGB_8888)
                val pixels = IntArray(img.width)
                for (y in 0 until img.height) {
                    for (x in 0 until img.width) {
                        val pos = y * rowStride + x * pixelStride
                        buffer.position(pos)
                        val r = buffer.get().toInt() and 0xFF
                        val g = buffer.get().toInt() and 0xFF
                        val b = buffer.get().toInt() and 0xFF
                        val a = buffer.get().toInt() and 0xFF
                        pixels[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    bmp.setPixels(pixels, 0, img.width, 0, y, img.width, 1)
                }

                val heads = detector?.detect(bmp) ?: emptyList()

                OverlayService.current?.let { svc ->
                    svc.updateHeads(heads, img.width, img.height)
                }
            } catch (_: Throwable) {
            } finally {
                img.close()
            }
        }, handler)

        return START_STICKY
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
