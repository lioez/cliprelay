package com.loez.cliprelay

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * Invisible trampoline for the Quick Settings tile. The QS shade owns focus,
 * so clipboard reads fail there; collapsing into this activity gives the app
 * a brief focused window, then it finishes without any UI.
 */
class SyncNowActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())

    private var reading = false
    private var focused = false
    private val started = android.os.SystemClock.elapsedRealtime()
    private fun elapsed() = android.os.SystemClock.elapsedRealtime() - started

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        AppContext.install(this)
        RelayService.ensureRunning(this)
        Trace.record("tile_wait")
        handler.postDelayed({
            if (!focused && !isFinishing) {
                Trace.record("tile_focus_timeout", elapsed())
                keepAliveLog("[磁贴] 控制中心未及时释放焦点，请在应用内点立即同步")
                closeWindow()
            }
        }, 1800)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && focused) closeWindow()
        if (hasFocus && !focused && !isFinishing) {
            focused = true
            Trace.record("tile_focus", elapsed())
            handler.postDelayed({
                if (!isFinishing) {
                    Trace.record("tile_read_timeout", elapsed())
                    keepAliveLog("[磁贴] 已获得焦点，未能及时读取剪贴板")
                    closeWindow()
                }
            }, 240)
            readClipboard()
        }
    }

    private fun readClipboard() {
        if (reading || isFinishing || isDestroyed || !hasWindowFocus()) return
        reading = true
        ClipboardWatcher.tryFocusedTileSync { success ->
            reading = false
            if (!isFinishing && !isDestroyed) {
                if (success) { Trace.record("tile_read", elapsed()); closeWindow() }
                else handler.postDelayed({ readClipboard() }, 45)
            }
        }
    }

    private fun closeWindow() {
        if (!isFinishing && !isDestroyed) finishAndRemoveTask()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
