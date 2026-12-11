package com.loez.cliprelay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File

data class ClipSnapshot(
    val kind: Kind,
    val text: String?,
    val png: ByteArray?,
    val width: Int,
    val height: Int,
    val hash: String
) {
    enum class Kind { TEXT, IMAGE }

    fun preview(): String = when (kind) {
        Kind.TEXT -> (text ?: "").replace("\n", " ⏎ ").take(40)
        Kind.IMAGE -> "图片 " + width + "x" + height
    }
}

/** Reads and writes the system clipboard, tracking our own writes for echo suppression. */
class ClipboardIO(private val context: Context) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val store = ConfigStore(context)

    @Volatile
    private var ownHash: String? = null

    @Volatile
    private var ownAt: Long = 0L

    fun read(): ClipSnapshot? {
        val clip = try {
            clipboard.primaryClip
        } catch (t: Throwable) {
            FaultJournal.record("clipboard_read_failed")
            LogBus.log("读取剪贴板异常：" + t.javaClass.simpleName)
            null
        } ?: return null
        if (clip.itemCount == 0) return null
        val item = clip.getItemAt(0) ?: return null
        val description = clip.description
        val uri = item.uri
        val imageUri = when {
            description?.hasMimeType("image/*") == true -> uri
            uri != null && isImageUri(uri) -> uri
            else -> null
        }
        if (imageUri != null) return readImage(imageUri)

        val text = try {
            item.text?.toString() ?: item.coerceToText(context)?.toString()
        } catch (t: Throwable) {
            null
        }
        if (text.isNullOrEmpty()) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        val limit = store.maxPayloadBytes()
        if (bytes.size > limit) {
            LogBus.log("文本 " + bytes.size + " 字节，超过上限 " + (limit / 1024 / 1024) + " MiB，已跳过")
            toast("文本太大，已跳过")
            return null
        }
        return ClipSnapshot(ClipSnapshot.Kind.TEXT, text, null, 0, 0, hashText(text))
    }

    private fun readImage(uri: Uri): ClipSnapshot? {
        val limit = store.maxPayloadBytes()
        val raw = try {
            readUriBytes(uri, limit)
        } catch (oversize: OversizeImage) {
            LogBus.log("图片超过上限 " + (limit / 1024 / 1024) + " MiB，已跳过")
            toast("图片太大，已跳过")
            return null
        } catch (t: Throwable) {
            FaultJournal.record("clipboard_read_failed")
            LogBus.log("读取图片失败：" + t.javaClass.simpleName)
            return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val bitmap: Bitmap = try {
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        } catch (t: OutOfMemoryError) {
            LogBus.log("图片解码内存不足，已跳过")
            return null
        } ?: return null
        val bitmapWidth = bitmap.width
        val bitmapHeight = bitmap.height
        val png = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        bitmap.recycle()
        if (png.size > limit) {
            LogBus.log("PNG " + png.size + " 字节，超过上限 " + (limit / 1024 / 1024) + " MiB，已跳过")
            toast("图片太大，已跳过")
            return null
        }
        val width = if (bounds.outWidth > 0) bounds.outWidth else bitmapWidth
        val height = if (bounds.outHeight > 0) bounds.outHeight else bitmapHeight
        return ClipSnapshot(ClipSnapshot.Kind.IMAGE, null, png, width, height, hashBytes("image", png))
    }

    private fun readUriBytes(uri: Uri, limit: Int): ByteArray {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("no stream for uri")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) throw OversizeImage()
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun isImageUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.getType(uri)?.startsWith("image/") == true
        } catch (t: Throwable) {
            false
        }
    }

    fun writeText(text: String): Boolean {
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText("cliprelay", text))
            markWritten(hashText(text))
            true
        } catch (t: Throwable) {
            FaultJournal.record("clipboard_write_failed")
            LogBus.log("写入文本失败：" + t.javaClass.simpleName)
            false
        }
    }

    fun writeImage(png: ByteArray): Boolean {
        return try {
            val file = File(context.cacheDir, "cliprelay-incoming.png")
            file.writeBytes(png)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "cliprelay", uri))
            markWritten(hashBytes("image", png))
            true
        } catch (t: Throwable) {
            FaultJournal.record("clipboard_write_failed")
            LogBus.log("写入图片失败：" + t.javaClass.simpleName)
            false
        }
    }

    fun markWritten(hash: String) {
        ownHash = hash
        ownAt = System.currentTimeMillis()
    }

    fun wroteRecently(windowMs: Long = 3000): Boolean {
        return System.currentTimeMillis() - ownAt < windowMs
    }

    fun addPrimaryClipListener(listener: ClipboardManager.OnPrimaryClipChangedListener) {
        Handler(Looper.getMainLooper()).post {
            try {
                clipboard.addPrimaryClipChangedListener(listener)
            } catch (t: Throwable) {
                LogBus.log("注册剪贴板监听失败：" + t.javaClass.simpleName)
            }
        }
    }

    fun removePrimaryClipListener(listener: ClipboardManager.OnPrimaryClipChangedListener) {
        Handler(Looper.getMainLooper()).post {
            try {
                clipboard.removePrimaryClipChangedListener(listener)
            } catch (t: Throwable) {
                // ignore
            }
        }
    }

    fun isOwnWrite(hash: String): Boolean {
        if (hash == ownHash && System.currentTimeMillis() - ownAt < 8000) return true
        return isSuppressed(hash)
    }

    private class OversizeImage : Exception()

    companion object {
        const val MAX_PAYLOAD_BYTES = 2 * 1024 * 1024

        @Volatile
        private var suppressedHash: String? = null

        @Volatile
        private var suppressedAt: Long = 0L

        /** Used by the UI when it copies logs/commands, so the watcher does not relay them. */
        fun markSuppressed(hash: String) {
            suppressedHash = hash
            suppressedAt = System.currentTimeMillis()
        }

        fun isSuppressed(hash: String): Boolean {
            return hash == suppressedHash && System.currentTimeMillis() - suppressedAt < 8000
        }

        fun hashText(text: String): String = hashBytes("text", text.toByteArray(Charsets.UTF_8))

        fun hashBytes(kind: String, bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update(kind.toByteArray(Charsets.US_ASCII))
            digest.update(0)
            digest.update(bytes)
            return ClipCrypto.hex(digest.digest())
        }

        fun toast(message: String) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(AppContext.get(), message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** Application context holder for log/toast helpers used outside an Activity. */
object AppContext {
    private var context: Context? = null

    fun install(context: Context) {
        this.context = context.applicationContext
    }

    fun get(): Context = context ?: throw IllegalStateException("AppContext not installed")
}
