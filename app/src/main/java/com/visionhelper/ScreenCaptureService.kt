package com.visionhelper

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import androidx.core.app.ServiceCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Service de premier plan : capture d'ecran (MediaProjection + ImageReader),
 * inference TFLite sur thread worker, surimpression et publication des stats.
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "VisionHelper"
        private const val CHANNEL_ID = "vision_helper_capture"
        private const val NOTIF_ID = 1
        private const val FRAME_INTERVAL_NORMAL_MS = 50L    // ~20 images/s max
        private const val FRAME_INTERVAL_BATTERY_MS = 150L  // ~6-7 images/s
        private const val STATS_PUBLISH_INTERVAL_MS = 200L
        private const val HISTORY_INTERVAL_MS = 1000L

        const val ACTION_STOP = "com.visionhelper.action.STOP"
        const val ACTION_REFRESH_OVERLAY = "com.visionhelper.action.REFRESH_OVERLAY"
    }

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var imageReader: ImageReader? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile private var detector: Detector? = null
    private var overlay: OverlayController? = null
    private lateinit var prefs: SharedPreferences

    @Volatile private var stopping = false
    @Volatile private var threshold = Prefs.DEFAULT_THRESHOLD
    @Volatile private var batterySaver = false
    @Volatile private var overlayEnabled = true

    @Volatile private var screenW = 0
    @Volatile private var screenH = 0
    private var screenDpi = 0

    // Cadence et statistiques (accedes uniquement depuis le thread worker).
    private var lastFrameAt = 0L
    private var lastProcessedAt = 0L
    private var lastStatsPublishAt = 0L
    private var lastHistoryAt = 0L
    private var frameCount = 0L
    private var fpsEma = 0f

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        when (key) {
            Prefs.KEY_THRESHOLD -> threshold = Prefs.threshold(sp)
            Prefs.KEY_BATTERY -> batterySaver = sp.getBoolean(Prefs.KEY_BATTERY, false)
            Prefs.KEY_OVERLAY -> {
                overlayEnabled = sp.getBoolean(Prefs.KEY_OVERLAY, true)
                applyOverlayPreference()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs.get(this)
        threshold = Prefs.threshold(prefs)
        batterySaver = prefs.getBoolean(Prefs.KEY_BATTERY, false)
        overlayEnabled = prefs.getBoolean(Prefs.KEY_OVERLAY, true)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        overlay = OverlayController(this)
        workerThread = HandlerThread("VisionHelperWorker").also { it.start() }
        workerHandler = Handler(workerThread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_OVERLAY -> {
                if (projection == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                overlayEnabled = prefs.getBoolean(Prefs.KEY_OVERLAY, true)
                applyOverlayPreference()
                return START_STICKY
            }
        }

        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else 0
        )

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            intent?.getParcelableExtra("data", Intent::class.java)
        else
            @Suppress("DEPRECATION") intent?.getParcelableExtra("data")

        if (resultCode != Activity.RESULT_OK || data == null) {
            Log.w(TAG, "Autorisation MediaProjection absente ou refusee")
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

        releaseCapture()
        stopping = false
        projection = mp

        val (w, h, dpi) = currentScreenMetrics()
        screenW = w
        screenH = h
        screenDpi = dpi

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG, "Capture arretee par le systeme")
                if (stopping) return
                // Libere la surface sur le thread worker pour ne pas fermer
                // l'ImageReader pendant une inference en cours.
                val wh = workerHandler
                val posted = wh?.post {
                    releaseDisplay()
                    mainHandler.post { stopSelf() }
                } ?: false
                if (!posted) {
                    releaseDisplay()
                    stopSelf()
                }
            }
        }
        projectionCallback = callback
        mp.registerCallback(callback, mainHandler)

        virtualDisplay = mp.createVirtualDisplay(
            "VisionHelper",
            w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, workerHandler
        )
        if (virtualDisplay == null) {
            Log.e(TAG, "createVirtualDisplay a echoue")
            releaseCapture()
            stopSelf()
            return START_NOT_STICKY
        }

        applyOverlayPreference()

        // Chargement du modele et inference sur le thread worker (jamais sur l'UI).
        val wh = workerHandler
        wh?.post {
            if (stopping) return@post
            try {
                val useGpu = prefs.getBoolean(Prefs.KEY_GPU, false)
                val det = Detector(applicationContext, useGpu)
                if (stopping) {
                    det.close()
                    return@post
                }
                detector?.close()
                detector = det
                // La capture a pu etre redimensionnee pendant le chargement du modele.
                val currentReader = imageReader
                if (currentReader != null) {
                    currentReader.setOnImageAvailableListener({ r -> onImageAvailable(r, det) }, wh)
                }
                mainHandler.post {
                    if (!stopping) {
                        AnalysisState.update(
                            DetectionStats(
                                running = true,
                                overlayActive = overlay?.isShowing() == true,
                                accelerator = det.acceleratorName
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Initialisation du moteur impossible", t)
                mainHandler.post { stopSelf() }
            }
        }

        return START_STICKY
    }

    /** Dimensions reelles de l'ecran dans l'orientation courante. */
    private fun currentScreenMetrics(): Triple<Int, Int, Int> {
        val dm = DisplayMetrics()
        var ok = false
        try {
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
                ok = dm.widthPixels > 0 && dm.heightPixels > 0
            }
        } catch (_: Throwable) {
        }
        if (!ok) dm.setTo(resources.displayMetrics)
        val dpi = if (dm.densityDpi > 0) dm.densityDpi else resources.displayMetrics.densityDpi
        return Triple(dm.widthPixels, dm.heightPixels, dpi)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Laisse le systeme appliquer la nouvelle rotation avant de redimensionner.
        mainHandler.postDelayed({ resizeDisplayIfNeeded() }, 60L)
    }

    /**
     * Recreer l'ImageReader et redimensionne le VirtualDisplay quand l'ecran
     * bascule portrait <-> paysage (par exemple passage du tableau de bord au jeu).
     */
    @Synchronized
    private fun resizeDisplayIfNeeded() {
        if (stopping || projection == null) return
        val vd = virtualDisplay ?: return
        val (w, h, dpi) = currentScreenMetrics()
        if (w == screenW && h == screenH) return

        val oldReader = imageReader
        try { oldReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}

        val newReader = try {
            ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        } catch (t: Throwable) {
            Log.e(TAG, "ImageReader impossible apres rotation", t)
            reattachReader(oldReader)
            return
        }
        try {
            vd.resize(w, h, dpi)
            vd.surface = newReader.surface
        } catch (t: Throwable) {
            Log.e(TAG, "Redimensionnement du VirtualDisplay impossible", t)
            try { newReader.close() } catch (_: Throwable) {}
            reattachReader(oldReader)
            return
        }

        imageReader = newReader
        screenW = w
        screenH = h
        screenDpi = dpi
        val det = detector
        val wh = workerHandler
        if (det != null && wh != null && !stopping) {
            newReader.setOnImageAvailableListener({ r -> onImageAvailable(r, det) }, wh)
        }
        // Fermeture de l'ancien lecteur sur le thread worker, apres l'image en cours.
        if (wh != null) {
            wh.post { try { oldReader?.close() } catch (_: Throwable) {} }
        } else {
            try { oldReader?.close() } catch (_: Throwable) {}
        }
        Log.d(TAG, "Capture redimensionnee ${w}x${h}")
    }

    private fun reattachReader(reader: ImageReader?) {
        val det = detector ?: return
        val wh = workerHandler ?: return
        if (reader == null || stopping) return
        try {
            reader.setOnImageAvailableListener({ r -> onImageAvailable(r, det) }, wh)
        } catch (_: Throwable) {
        }
    }

    /** A appeler sur le thread principal. */
    private fun applyOverlayPreference() {
        val ov = overlay ?: return
        if (overlayEnabled && !stopping) {
            if (!ov.show()) Log.w(TAG, "Overlay non affiche (permission manquante ?)")
        } else {
            ov.hide()
        }
        val s = AnalysisState.stats
        if (s.running && s.overlayActive != ov.isShowing()) {
            AnalysisState.update(s.copy(overlayActive = ov.isShowing()))
        }
    }

    /** Callback ImageReader : s'execute sur le thread worker, une image a la fois. */
    private fun onImageAvailable(reader: ImageReader, det: Detector) {
        if (stopping) {
            dropLatestImage(reader)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val interval = if (batterySaver) FRAME_INTERVAL_BATTERY_MS else FRAME_INTERVAL_NORMAL_MS
        if (now - lastFrameAt < interval) {
            dropLatestImage(reader)
            return
        }
        lastFrameAt = now

        val img = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            null
        } ?: return
        val t0 = System.nanoTime()
        val result = try {
            det.detect(img, threshold)
        } catch (t: Throwable) {
            Log.e(TAG, "Erreur d'inference", t)
            img.close()
            return
        }
        img.close()
        val t1 = System.nanoTime()
        val inferenceMs = (t1 - t0) / 1_000_000f

        // FPS d'analyse : moyenne glissante de l'intervalle entre deux analyses.
        if (lastProcessedAt > 0L) {
            val dt = (t1 - lastProcessedAt) / 1_000_000_000f
            if (dt > 0f) {
                val inst = 1f / dt
                fpsEma = if (fpsEma <= 0f) inst else fpsEma * 0.85f + inst * 0.15f
            }
        }
        lastProcessedAt = t1
        frameCount++

        // Remappage des boites letterbox 320x320 -> coordonnees ecran.
        val sw = screenW
        val sh = screenH
        var heads = 0
        var persons = 0
        var maxConf = 0f
        val overlayBoxes = ArrayList<OverlayView.Box>(result.detections.size)
        for (d in result.detections) {
            val lx = d.cx * Detector.INPUT_SIZE
            val ly = d.cy * Detector.INPUT_SIZE
            val lw = d.w * Detector.INPUT_SIZE
            val lh = d.h * Detector.INPUT_SIZE
            val cx = (lx - result.padX) / result.scale
            val cy = (ly - result.padY) / result.scale
            val bw = lw / result.scale
            val bh = lh / result.scale
            if (cx < 0f || cy < 0f || cx > sw || cy > sh) continue
            val isHead = d.classId == Detector.CLASS_HEAD
            if (isHead) heads++ else persons++
            if (d.conf > maxConf) maxConf = d.conf
            // L'overlay ne dessine que les tetes : cadre rouge + croix cyan.
            if (!isHead) continue
            overlayBoxes.add(
                OverlayView.Box(
                    left = cx - bw / 2f,
                    top = cy - bh / 2f,
                    right = cx + bw / 2f,
                    bottom = cy + bh / 2f,
                    confidence = d.conf
                )
            )
        }

        val stats = DetectionStats(
            running = true,
            heads = heads,
            persons = persons,
            maxConfidence = maxConf,
            fps = fpsEma,
            inferenceMs = inferenceMs,
            frames = frameCount,
            overlayActive = overlay?.isShowing() == true,
            accelerator = det.acceleratorName
        )
        overlay?.update(overlayBoxes, stats)

        val wall = SystemClock.elapsedRealtime()
        if (lastStatsPublishAt == 0L || wall - lastStatsPublishAt >= STATS_PUBLISH_INTERVAL_MS) {
            lastStatsPublishAt = wall
            AnalysisState.update(stats)
        }
        if (lastHistoryAt == 0L || wall - lastHistoryAt >= HISTORY_INTERVAL_MS) {
            lastHistoryAt = wall
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            AnalysisState.addHistory(
                HistoryEntry(time, heads, persons, maxConf, fpsEma, inferenceMs)
            )
        }
    }

    private fun dropLatestImage(reader: ImageReader) {
        try {
            reader.acquireLatestImage()?.close()
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun releaseDisplay() {
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
    }

    @Synchronized
    private fun releaseCapture() {
        releaseDisplay()
        val p = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        try { if (cb != null) p?.unregisterCallback(cb) } catch (_: Throwable) {}
        try { p?.stop() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        stopping = true
        mainHandler.removeCallbacksAndMessages(null)
        try { prefs.unregisterOnSharedPreferenceChangeListener(prefsListener) } catch (_: Throwable) {}
        overlay?.hide()

        val w = workerHandler
        val wt = workerThread
        workerHandler = null
        workerThread = null
        val cleanup = Runnable {
            releaseCapture()
            detector?.close()
            detector = null
            wt?.quitSafely()
        }
        if (w != null) {
            if (!w.post(cleanup)) cleanup.run()
        } else {
            cleanup.run()
        }

        AnalysisState.update(DetectionStats(running = false))
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopCapture = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_stat_vision)
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.notif_action_stop), stopCapture)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }
}
