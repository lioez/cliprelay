package com.loez.cliprelay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Focus-grabbing 1x1 transparent overlay for background clipboard reads on Android 10+:
 * - Prefers TYPE_ACCESSIBILITY_OVERLAY via RelayA11yService when bound (no SYSTEM_ALERT_WINDOW needed).
 * - Falls back to TYPE_APPLICATION_OVERLAY when SYSTEM_ALERT_WINDOW is granted.
 * Hard-capped at 290 ms so focus returns immediately.
 */
class OverlayReader(private val context: Context, private val clipboard: ClipboardIO) {
    private val handler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var busy = false

    private var pendingCallback: ((ClipSnapshot?) -> Unit)? = null

    fun available(): Boolean = RelayA11yService.instance != null || Settings.canDrawOverlays(context)

    fun read(onDone: (ClipSnapshot?) -> Unit) {
        if (!available()) {
            onDone(null)
            return
        }
        handler.post {
            if (busy) {
                val replaced = pendingCallback
                pendingCallback = onDone
                replaced?.invoke(null)
                return@post
            }
            val started = android.os.SystemClock.elapsedRealtime()
            Trace.record("overlay_start", started)
            busy = true
            showAndRead(onDone)
        }
    }

    private fun releaseAndDrain(allowNext: Boolean) {
        busy = false
        val next = pendingCallback
        pendingCallback = null
        if (next != null && allowNext && available()) {
            val started = android.os.SystemClock.elapsedRealtime()
            Trace.record("overlay_start", started)
            busy = true
            handler.post { showAndRead(next) }
        } else {
            next?.invoke(null)
        }
    }

    private fun showAndRead(onDone: (ClipSnapshot?) -> Unit) {
        val a11y = RelayA11yService.instance
        val canAppOverlay = Settings.canDrawOverlays(context)

        val candidates = buildList {
            if (a11y != null) {
                add(a11y as Context to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            }
            if (canAppOverlay) {
                add(context to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            }
        }
        if (candidates.isEmpty()) {
            releaseAndDrain(allowNext = false)
            onDone(null)
            return
        }

        var activeWm: WindowManager? = null
        var activeView: View? = null
        for ((hostContext, windowType) in candidates) {
            val wm = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val candidateView = View(hostContext)
            val params = WindowManager.LayoutParams(
                1,
                1,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0.01f
                title = "cliprelay-focus"
            }
            try {
                wm.addView(candidateView, params)
                activeWm = wm
                activeView = candidateView
                break
            } catch (t: Throwable) {
                LogBus.log("悬浮窗抢焦点尝试失败（type=$windowType）：" + t.javaClass.simpleName)
            }
        }

        val windowManager = activeWm
        val view = activeView
        if (windowManager == null || view == null) {
            FaultJournal.record("overlay_failed")
            releaseAndDrain(allowNext = false)
            onDone(null)
            return
        }

        var finished = false
        var attempts = 0

        fun detach(success: Boolean) {
            finished = true
            Trace.record(if (!success) "overlay_empty" else "overlay_success",
                if (view.hasWindowFocus()) 1 else 0, attempts.toLong())
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Throwable) {
                // already detached
            }
            releaseAndDrain(allowNext = true)
        }

        fun finish(snapshot: ClipSnapshot?) {
            if (finished) return
            detach(snapshot != null)
            onDone(snapshot)
        }

        val poll = object : Runnable {
            override fun run() {
                if (finished) return
                when (val captured = clipboard.captureFocused()) {
                    is FocusedClip.Ready -> finish(captured.snapshot)
                    is FocusedClip.PendingImage -> {
                        detach(true)
                        ioScope.launch {
                            val snapshot = clipboard.finishImageCapture(captured.stream, captured.mime)
                            handler.post { onDone(snapshot) }
                        }
                    }
                    FocusedClip.SkippedSensitive, FocusedClip.OwnWrite -> finish(null)
                    null -> {
                        if (attempts >= 3) {
                            finish(null)
                        } else {
                            attempts++
                            handler.postDelayed(this, 70)
                        }
                    }
                }
            }
        }
        handler.postDelayed(poll, 60)
        handler.postDelayed({ finish(null) }, 290)
    }
}
