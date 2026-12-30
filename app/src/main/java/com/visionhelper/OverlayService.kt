package com.visionhelper

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast

data class HeadBox(val x: Float, val y: Float, val w: Float, val h: Float, val conf: Float)

class OverlayService : Service() {

    private var view: OverlayView? = null
    private lateinit var wm: WindowManager

    companion object {
        var current: OverlayService? = null
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        current = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        view = OverlayView(this)
        try {
            wm.addView(view, lp)
            Toast.makeText(this, "Overlay ajouté à l'écran", Toast.LENGTH_LONG).show()
        } catch (e: Throwable) {
            Toast.makeText(this, "Erreur overlay: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun updateHeads(heads: List<HeadBox>, srcW: Int, srcH: Int) {
        view?.setHeads(heads, srcW, srcH)
    }

    override fun onDestroy() {
        view?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        view = null
        if (current === this) current = null
        super.onDestroy()
    }
}
