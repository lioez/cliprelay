package com.loez.cliprelay

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle

/**
 * Debug-only helper used by the build's device tests: sets the clipboard from
 * an adb extra, then finishes. Not present in release builds.
 */
class ClipboardProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getStringExtra("text") ?: "cliprelay-probe"
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("probe", text))
        finish()
    }
}
