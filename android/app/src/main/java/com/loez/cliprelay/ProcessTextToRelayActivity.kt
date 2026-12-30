package com.loez.cliprelay

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Zero-permission entry registered in Android's floating text-selection toolbar (ACTION_PROCESS_TEXT).
 * Appears alongside Copy/Paste in standard system text views and sends selected text with one tap.
 */
class ProcessTextToRelayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appContext = applicationContext
        AppContext.install(appContext)
        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            if (text.isNullOrEmpty()) {
                ClipboardIO.toast("选中的文本为空")
            } else {
                val snapshot = ClipboardIO(appContext).readSharedText(text)
                if (snapshot == null) {
                    ClipboardIO.toast("文本超过大小上限")
                } else {
                    val notice = RelayService.sendShared(appContext, snapshot)
                    if (notice != null) ClipboardIO.toast(notice)
                }
            }
        }
        finish()
    }
}
