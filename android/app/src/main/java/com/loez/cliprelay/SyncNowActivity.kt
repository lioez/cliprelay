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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContext.install(this)
        RelayService.ensureRunning(this)
        handler.postDelayed({ closeWindow() }, 400)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) readClipboard()
    }

    private fun readClipboard() {
        if (reading || isFinishing || isDestroyed || !hasWindowFocus()) return
        reading = true
        ClipboardWatcher.tryFocusedTileSync { success ->
            reading = false
            if (!isFinishing && !isDestroyed) {
                if (success) closeWindow()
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
