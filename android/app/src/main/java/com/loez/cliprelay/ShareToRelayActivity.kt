package com.loez.cliprelay

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * Pure sizing helpers for fitting shared gallery photos inside the 2 MiB JSON plaintext budget.
 * Base64 expands PNG bytes by ~4/3, so raw PNG must stay below ~75% of the plaintext cap.
 */
internal object ShareImageSizing {
    private const val JSON_OVERHEAD = 512
    private const val MIN_EDGE = 240

    fun maxPngBytes(maxPlaintextBytes: Int): Int {
        val usable = (maxPlaintextBytes - JSON_OVERHEAD).coerceAtLeast(1024)
        return (usable * 3) / 4
    }

    fun sampleSize(width: Int, height: Int, maxLongEdge: Int): Int {
        var sample = 1
        var longest = maxOf(width, height)
        while (longest / 2 >= maxLongEdge) {
            sample *= 2
            longest /= 2
        }
        return sample
    }

    fun nextDimensions(width: Int, height: Int, currentBytes: Int, maxBytes: Int): Pair<Int, Int>? {
        if (width <= MIN_EDGE && height <= MIN_EDGE) return null
        val ratio = sqrt(maxBytes.toDouble() / currentBytes.toDouble()).coerceIn(0.45, 0.85) * 0.92
        val nextW = (width * ratio).toInt().coerceAtLeast(1)
        val nextH = (height * ratio).toInt().coerceAtLeast(1)
        if (nextW >= width && nextH >= height) {
            return (width * 3 / 4).coerceAtLeast(1) to (height * 3 / 4).coerceAtLeast(1)
        }
        return nextW to nextH
    }
}

/**
 * No-display receiver registered in Android's system Share Sheet (ACTION_SEND).
 * Uses Theme.NoDisplay and finishes synchronously inside onCreate() so OriginOS
 * never draws a floating window frame, while decoding and sending run in background.
 */
class ShareToRelayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContext.install(applicationContext)
        handleShare(intent)
        finish()
    }

    private fun handleShare(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_SEND) return
        val mime = intent.type.orEmpty()
        val appContext = applicationContext

        if (mime.startsWith("image/")) {
            val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            if (uri == null) {
                ClipboardIO.toast("未获取到分享的图片")
                return
            }
            val resolvedMime = contentResolver.getType(uri).orEmpty().ifBlank { mime }
            // Open the InputStream synchronously while FLAG_GRANT_READ_URI_PERMISSION is active,
            // then finish() immediately and drain/decode/compress completely on Dispatchers.IO.
            val openedStream = try {
                contentResolver.openInputStream(uri)
            } catch (t: Throwable) {
                FaultJournal.record("clipboard_read_failed")
                LogBus.log("打开分享图片失败：" + t.javaClass.simpleName)
                null
            }
            if (openedStream == null) {
                ClipboardIO.toast("无法读取分享的图片")
                return
            }
            val io = ClipboardIO(appContext)
            shareScope.launch {
                val tempFile = copyStreamToTempFile(appContext, openedStream)
                if (tempFile == null) {
                    ClipboardIO.toast("图片文件过大或无法读取")
                    return@launch
                }
                try {
                    val snapshot = io.readSharedImageFile(tempFile, resolvedMime)
                    if (snapshot == null) {
                        ClipboardIO.toast("图片过大或无法解码")
                    } else {
                        val notice = RelayService.sendShared(appContext, snapshot)
                        if (notice != null) ClipboardIO.toast(notice)
                    }
                } finally {
                    tempFile.delete()
                }
            }
            return
        }

        if (mime.startsWith("text/")) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(appContext)?.toString()
            if (text.isNullOrEmpty()) {
                ClipboardIO.toast("分享的文本为空")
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
    }

    private fun copyStreamToTempFile(appContext: android.content.Context, input: java.io.InputStream): java.io.File? {
        val file = java.io.File(appContext.cacheDir, "share-incoming-" + System.nanoTime() + ".bin")
        return try {
            input.use { src ->
                file.outputStream().use { dst ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0L
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_SOURCE_IMAGE_BYTES) {
                            file.delete()
                            return null
                        }
                        dst.write(buf, 0, n)
                    }
                }
            }
            file
        } catch (t: Throwable) {
            file.delete()
            FaultJournal.record("clipboard_read_failed")
            LogBus.log("缓存分享图片失败：" + t.javaClass.simpleName)
            null
        }
    }

    companion object {
        private const val MAX_SOURCE_IMAGE_BYTES = 512L * 1024 * 1024
        private val shareScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
