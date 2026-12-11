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
 * Persistent 1x1 transparent overlay that keeps the process visible to the
 * system while the relay runs. It never takes focus or touches.
 *
 * When an accessibility service is bound the window uses
 * TYPE_ACCESSIBILITY_OVERLAY (no SYSTEM_ALERT_WINDOW needed, same as GKD);
 * otherwise it falls back to TYPE_APPLICATION_OVERLAY.
 */
class KeepAliveOverlay(
    private val context: Context,
    val accessibilityType: Boolean
) {
    private val handler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: View? = null

    @Volatile
    private var added = false
    @Volatile private var dismissed = false
    private val retryDelays = longArrayOf(250L, 750L, 1500L)

    fun isShowing(): Boolean = added

    fun show() {
        handler.post { addWithRetry(0) }
    }

    fun hide() {
        dismissed = true
        handler.removeCallbacksAndMessages(null)
        handler.post {
            val current = view
            view = null
            added = false
            if (current != null) {
                try {
                    windowManager.removeViewImmediate(current)
                } catch (t: Throwable) {
                    // already detached
                }
            }
        }
    }

    private fun addWithRetry(attempt: Int) {
        if (added || dismissed) return
        if (!accessibilityType && !Settings.canDrawOverlays(context)) {
            keepAliveLog("[保活] 常驻悬浮窗：无悬浮窗权限，保活仅靠前台服务")
            return
        }
        val windowType = if (accessibilityType) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val overlay = View(context)
        val params = WindowManager.LayoutParams(
            1,
            1,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.START or Gravity.TOP
        params.x = 0
        params.y = 0
        // GKD uses 0f; 0.01f still counts as a visible overlay on Android 15/16.
        params.alpha = 0.01f
        params.setTitle(if (accessibilityType) "cliprelay-keepalive-a11y" else "cliprelay-keepalive")
        try {
            windowManager.addView(overlay, params)
            view = overlay
            added = true
            keepAliveLog(
                "[保活] 常驻 1x1 悬浮窗已挂载（" +
                    (if (accessibilityType) "a11y" else "app") +
                    "，type=" + windowType + "，alpha 0.01）"
            )
        } catch (t: WindowManager.BadTokenException) {
            if (attempt < retryDelays.size) {
                keepAliveLog("[保活] 悬浮窗 BadToken，第 " + (attempt + 1) + " 次重试")
                handler.postDelayed({ addWithRetry(attempt + 1) }, retryDelays[attempt])
            } else {
                keepAliveLog("[保活] 常驻悬浮窗挂载失败，已重试 3 次")
            }
        } catch (t: Throwable) {
            keepAliveLog("[保活] 常驻悬浮窗挂载失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
        }
    }
}
