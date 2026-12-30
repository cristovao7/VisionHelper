package com.visionhelper

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences

    private lateinit var viewStatusDot: View
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatusSubtitle: TextView
    private lateinit var btnStart: MaterialButton
    private lateinit var btnStop: MaterialButton
    private lateinit var tvDetections: TextView
    private lateinit var tvDetectionsSub: TextView
    private lateinit var tvConfidence: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvInference: TextView
    private lateinit var tvEngine: TextView
    private lateinit var sliderThreshold: Slider
    private lateinit var tvThreshold: TextView
    private lateinit var switchBattery: MaterialSwitch
    private lateinit var switchOverlay: MaterialSwitch
    private lateinit var switchGpu: MaterialSwitch
    private lateinit var llHistory: LinearLayout
    private lateinit var tvHistoryEmpty: TextView
    private lateinit var btnClearHistory: MaterialButton

    private val statsListener: (DetectionStats) -> Unit = { stats ->
        runOnUiThread { renderStats(stats) }
    }

    private val historyListener: () -> Unit = {
        runOnUiThread { renderHistory() }
    }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val svc = Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra("resultCode", result.resultCode)
                    putExtra("data", result.data)
                }
                ContextCompat.startForegroundService(this, svc)
            } else {
                Toast.makeText(this, R.string.toast_capture_refused, Toast.LENGTH_SHORT).show()
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* rien a faire */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs.get(this)

        viewStatusDot = findViewById(R.id.viewStatusDot)
        tvStatusTitle = findViewById(R.id.tvStatusTitle)
        tvStatusSubtitle = findViewById(R.id.tvStatusSubtitle)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        tvDetections = findViewById(R.id.tvDetections)
        tvDetectionsSub = findViewById(R.id.tvDetectionsSub)
        tvConfidence = findViewById(R.id.tvConfidence)
        tvFps = findViewById(R.id.tvFps)
        tvInference = findViewById(R.id.tvInference)
        tvEngine = findViewById(R.id.tvEngine)
        sliderThreshold = findViewById(R.id.sliderThreshold)
        tvThreshold = findViewById(R.id.tvThreshold)
        switchBattery = findViewById(R.id.switchBattery)
        switchOverlay = findViewById(R.id.switchOverlay)
        switchGpu = findViewById(R.id.switchGpu)
        llHistory = findViewById(R.id.llHistory)
        tvHistoryEmpty = findViewById(R.id.tvHistoryEmpty)
        btnClearHistory = findViewById(R.id.btnClearHistory)

        // Seuil de confiance : le Slider va de 5 a 95 (pas de 5), soit 0.05 a 0.95.
        sliderThreshold.value = (Prefs.threshold(prefs) * 100f).roundToInt()
            .coerceIn(5, 95).toFloat()
        tvThreshold.text = String.format(Locale.US, "%.2f", Prefs.threshold(prefs))
        sliderThreshold.addOnChangeListener { _, value, fromUser ->
            val threshold = value / 100f
            tvThreshold.text = String.format(Locale.US, "%.2f", threshold)
            if (fromUser) {
                prefs.edit().putFloat(Prefs.KEY_THRESHOLD, threshold).apply()
            }
        }

        switchBattery.isChecked = prefs.getBoolean(Prefs.KEY_BATTERY, false)
        switchBattery.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.KEY_BATTERY, checked).apply()
        }

        switchOverlay.isChecked = prefs.getBoolean(Prefs.KEY_OVERLAY, true)
        switchOverlay.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.KEY_OVERLAY, checked).apply()
            if (checked && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, R.string.toast_overlay_permission, Toast.LENGTH_LONG).show()
                requestOverlayPermission()
            }
        }

        switchGpu.isChecked = prefs.getBoolean(Prefs.KEY_GPU, false)
        switchGpu.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.KEY_GPU, checked).apply()
        }

        btnStart.setOnClickListener { onStartClicked() }
        btnStop.setOnClickListener {
            stopService(Intent(this, ScreenCaptureService::class.java))
        }
        btnClearHistory.setOnClickListener { AnalysisState.clearHistory() }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        renderStats(AnalysisState.stats)
        renderHistory()
    }

    private fun onStartClicked() {
        if (prefs.getBoolean(Prefs.KEY_OVERLAY, true) && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.toast_overlay_permission, Toast.LENGTH_LONG).show()
            requestOverlayPermission()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun requestOverlayPermission() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Throwable) {
                Toast.makeText(
                    this,
                    R.string.toast_overlay_settings_unavailable,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Au retour de l'ecran d'autorisation "Afficher par-dessus", applique
        // immediatement l'overlay si la capture tourne deja.
        val enabled = prefs.getBoolean(Prefs.KEY_OVERLAY, true)
        val stats = AnalysisState.stats
        if (enabled && stats.running && !stats.overlayActive && Settings.canDrawOverlays(this)) {
            try {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_REFRESH_OVERLAY)
                )
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AnalysisState.addListener(statsListener)
        AnalysisState.addHistoryListener(historyListener)
        renderStats(AnalysisState.stats)
        renderHistory()
    }

    override fun onStop() {
        AnalysisState.removeListener(statsListener)
        AnalysisState.removeHistoryListener(historyListener)
        super.onStop()
    }

    private fun renderStats(stats: DetectionStats) {
        val running = stats.running
        tvStatusTitle.setText(if (running) R.string.status_running else R.string.status_stopped)
        tvStatusSubtitle.setText(if (running) R.string.status_running_sub else R.string.status_stopped_sub)
        viewStatusDot.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (running) R.color.accent else R.color.text_muted)
        )
        btnStart.isEnabled = !running
        btnStop.isEnabled = running
        btnStart.alpha = if (running) 0.45f else 1f
        btnStop.alpha = if (running) 1f else 0.45f

        tvDetections.text = (stats.heads + stats.persons).toString()
        tvDetectionsSub.text = buildString {
            append(stats.heads).append(if (stats.heads > 1) " têtes" else " tête")
            append(" · ")
            append(stats.persons).append(if (stats.persons > 1) " joueurs" else " joueur")
        }
        tvConfidence.text = if (running) {
            "${(stats.maxConfidence * 100f).roundToInt()} %"
        } else {
            getString(R.string.value_none)
        }
        tvFps.text = if (running) String.format(Locale.US, "%.1f", stats.fps) else "0.0"
        tvInference.text = if (running) {
            String.format(Locale.US, "%.0f ms", stats.inferenceMs)
        } else {
            getString(R.string.value_none_ms)
        }
        val overlayText = getString(if (stats.overlayActive) R.string.overlay_on else R.string.overlay_off)
        tvEngine.text = getString(
            R.string.engine_format,
            stats.accelerator,
            stats.frames,
            overlayText
        )
    }

    private fun renderHistory() {
        val entries = AnalysisState.historySnapshot()
        llHistory.removeAllViews()
        tvHistoryEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        btnClearHistory.isEnabled = entries.isNotEmpty()
        val padV = (4 * resources.displayMetrics.density).toInt()
        for (e in entries) {
            val tv = TextView(this)
            tv.text = String.format(
                Locale.US,
                "%s   %d tête%s · %d joueur%s   conf. %d %%   %.1f FPS · %.0f ms",
                e.time,
                e.heads, if (e.heads > 1) "s" else "",
                e.persons, if (e.persons > 1) "s" else "",
                (e.maxConfidence * 100f).roundToInt(),
                e.fps,
                e.inferenceMs
            )
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            tv.textSize = 12f
            tv.setPadding(0, padV, 0, padV)
            llHistory.addView(tv)
        }
    }
}
