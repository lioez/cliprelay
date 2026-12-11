package com.loez.cliprelay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Last-resort clipboard read: show a 1x1 transparent, focusable overlay, let
 * it take window focus, read the clipboard, remove it. Hard-capped at 290 ms.
 */
class OverlayReader(private val context: Context, private val clipboard: ClipboardIO) {
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var busy = false

    fun available(): Boolean = Settings.canDrawOverlays(context)

    fun read(onDone: (ClipSnapshot?) -> Unit) {
        if (busy || !available()) {
            onDone(null)
            return
        }
        busy = true
        handler.post { showAndRead(onDone) }
    }

    private fun showAndRead(onDone: (ClipSnapshot?) -> Unit) {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = View(context)
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 0
        params.y = 0
        params.alpha = 0.01f
        params.setTitle("cliprelay-focus")

        var finished = false
        var attempts = 0

        fun finish(snapshot: ClipSnapshot?) {
            if (finished) return
            finished = true
            try {
                windowManager.removeViewImmediate(view)
            } catch (t: Throwable) {
                // already detached
            }
            busy = false
            onDone(snapshot)
        }

        try {
            windowManager.addView(view, params)
        } catch (t: Throwable) {
            FaultJournal.record("overlay_failed")
            LogBus.log("悬浮窗创建失败：" + t.javaClass.simpleName)
            busy = false
            onDone(null)
            return
        }

        val poll = object : Runnable {
            override fun run() {
                if (finished) return
                val snapshot = clipboard.read()
                if (snapshot != null || attempts >= 3) {
                    finish(snapshot)
                } else {
                    attempts++
                    handler.postDelayed(this, 70)
                }
            }
        }
        handler.postDelayed(poll, 60)
        handler.postDelayed({ finish(null) }, 290)
    }
}
