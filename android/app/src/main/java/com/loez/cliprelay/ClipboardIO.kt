package com.loez.cliprelay

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

sealed class FocusedClip {
    data class Ready(val snapshot: ClipSnapshot) : FocusedClip()
    data class PendingImage(val stream: InputStream, val mime: String) : FocusedClip()
    data object SkippedSensitive : FocusedClip()
    data object OwnWrite : FocusedClip()
}

data class ClipSnapshot(
    val kind: Kind,
    val text: String?,
    val png: ByteArray?,
    val width: Int,
    val height: Int,
    val hash: String,
    val mime: String = "image/png"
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
        return when (val captured = captureFocused()) {
            is FocusedClip.Ready -> captured.snapshot
            is FocusedClip.PendingImage -> finishImageCapture(captured.stream, captured.mime)
            FocusedClip.SkippedSensitive, FocusedClip.OwnWrite, null -> null
        }
    }

    /**
     * Captures the current clipboard while the caller holds window focus.
     * For image URIs, opens the InputStream immediately while the temporary
     * ClipData URI grant is active so heavy decoding can run off the main thread.
     */
    fun captureFocused(): FocusedClip? {
        val skipSensitive = store.skipSensitiveEnabled()
        if (skipSensitive) {
            val preDesc = try {
                clipboard.primaryClipDescription
            } catch (_: Throwable) {
                null
            }
            if (isSensitiveDescription(preDesc)) {
                LogBus.log("已跳过系统标记为敏感的剪贴板内容（预检）")
                return FocusedClip.SkippedSensitive
            }
        }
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
        if (SensitiveClipPolicy.shouldSkip(skipSensitive, isSensitiveDescription(description))) {
            LogBus.log("已跳过系统标记为敏感的剪贴板内容")
            return FocusedClip.SkippedSensitive
        }
        val uri = item.uri
        val imageUri = when {
            description?.hasMimeType("image/*") == true -> uri
            uri != null && isImageUri(uri) -> uri
            else -> null
        }
        if (imageUri != null) {
            if (isOwnImageUri(imageUri)) {
                return FocusedClip.OwnWrite
            }
            val mime = try {
                context.contentResolver.getType(imageUri).orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val stream = try {
                context.contentResolver.openInputStream(imageUri)
            } catch (t: SecurityException) {
                FaultJournal.record("clipboard_read_failed")
                LogBus.log("读取图片失败：无权访问来源应用剪贴板图片（可用系统“分享→剪贴桥”发送）")
                null
            } catch (t: Throwable) {
                FaultJournal.record("clipboard_read_failed")
                LogBus.log("读取图片失败：" + t.javaClass.simpleName)
                null
            } ?: return null
            return FocusedClip.PendingImage(stream, mime)
        }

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
        return FocusedClip.Ready(ClipSnapshot(ClipSnapshot.Kind.TEXT, text, null, 0, 0, hashText(text)))
    }

    fun finishImageCapture(stream: InputStream, mime: String): ClipSnapshot? {
        val tempFile = copyStreamToTempFile(stream) ?: return null
        return try {
            val snapshot = readSharedImageFile(tempFile, mime)
            if (snapshot == null) {
                toast("图片过大或无法读取")
            }
            snapshot
        } finally {
            tempFile.delete()
        }
    }

    fun readSharedImageFile(file: File, sourceMime: String): ClipSnapshot? {
        val limit = store.maxPayloadBytes()
        val maxImageBytes = ShareImageSizing.maxPngBytes(limit)
        val bitmap = decodeScaledBitmapFile(file, maxLongEdge = 2560) ?: return null
        var current = bitmap
        try {
            val lowerMime = sourceMime.lowercase()
            val isCameraPhoto = lowerMime.contains("jpeg") ||
                lowerMime.contains("jpg") ||
                lowerMime.contains("heif") ||
                lowerMime.contains("heic")
            val tryLosslessFirst = !isCameraPhoto && (current.width.toLong() * current.height.toLong() <= 2_500_000L)

            if (tryLosslessFirst) {
                // For WEBP_LOSSLESS, quality controls speed vs effort (still 100% lossless); 75 is ~5x faster than 100.
                val (losslessFormat, losslessMime, losslessEffort) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Triple(Bitmap.CompressFormat.WEBP_LOSSLESS, "image/webp", 75)
                } else {
                    Triple(Bitmap.CompressFormat.PNG, "image/png", 100)
                }
                val lossless = compressBitmap(current, losslessFormat, losslessEffort)
                if (lossless.size <= maxImageBytes) {
                    return ClipSnapshot(
                        ClipSnapshot.Kind.IMAGE, null, lossless, current.width, current.height,
                        hashBytes("image", lossless), losslessMime
                    )
                }
            }

            // Visually lossless WebP (q=92 -> q=86) keeps up to 2560px sharpness for camera photos in < 0.6s.
            val lossyFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            for (quality in intArrayOf(92, 86)) {
                val lossy = compressBitmap(current, lossyFormat, quality)
                if (lossy.size <= maxImageBytes) {
                    return ClipSnapshot(
                        ClipSnapshot.Kind.IMAGE, null, lossy, current.width, current.height,
                        hashBytes("image", lossy), "image/webp"
                    )
                }
            }

            // Only if still over cap, gently downscale while preserving aspect ratio (never crop).
            while (true) {
                val encoded = compressBitmap(current, lossyFormat, 86)
                if (encoded.size <= maxImageBytes) {
                    return ClipSnapshot(
                        ClipSnapshot.Kind.IMAGE, null, encoded, current.width, current.height,
                        hashBytes("image", encoded), "image/webp"
                    )
                }
                val (nextW, nextH) = ShareImageSizing.nextDimensions(current.width, current.height, encoded.size, maxImageBytes)
                    ?: return null
                val scaled = Bitmap.createScaledBitmap(current, nextW, nextH, true)
                if (current !== bitmap && !current.isRecycled) current.recycle()
                current = scaled
            }
        } catch (t: OutOfMemoryError) {
            LogBus.log("分享图片内存不足，已跳过")
            return null
        } catch (t: Throwable) {
            FaultJournal.record("clipboard_read_failed")
            LogBus.log("处理分享图片失败：" + t.javaClass.simpleName)
            return null
        } finally {
            if (current !== bitmap && !current.isRecycled) current.recycle()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun compressBitmap(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray {
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(format, quality, out)
            out.toByteArray()
        }
    }

    private fun decodeScaledBitmapFile(file: File, maxLongEdge: Int): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(file)
                return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w > maxLongEdge || h > maxLongEdge) {
                        val ratio = maxLongEdge.toDouble() / maxOf(w, h).toDouble()
                        decoder.setTargetSize(
                            (w * ratio).toInt().coerceAtLeast(1),
                            (h * ratio).toInt().coerceAtLeast(1)
                        )
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sampleSize = ShareImageSizing.sampleSize(bounds.outWidth, bounds.outHeight, maxLongEdge)
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeFile(file.path, opts) ?: return null
            if (decoded.width > maxLongEdge || decoded.height > maxLongEdge) {
                val ratio = maxLongEdge.toDouble() / maxOf(decoded.width, decoded.height).toDouble()
                val targetW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                val resized = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (resized !== decoded) decoded.recycle()
                resized
            } else {
                decoded
            }
        } catch (t: OutOfMemoryError) {
            LogBus.log("解码分享图片内存不足")
            null
        } catch (t: Throwable) {
            FaultJournal.record("clipboard_read_failed")
            LogBus.log("读取分享图片失败：" + t.javaClass.simpleName)
            null
        }
    }

    fun readSharedText(text: String): ClipSnapshot? {
        if (text.isEmpty()) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        val limit = store.maxPayloadBytes()
        if (bytes.size > limit) return null
        return ClipSnapshot(ClipSnapshot.Kind.TEXT, text, null, 0, 0, hashText(text))
    }

    private fun copyStreamToTempFile(input: InputStream): File? {
        val file = File(context.cacheDir, "clip-incoming-" + System.nanoTime() + ".bin")
        return try {
            input.use { src ->
                file.outputStream().use { dst ->
                    val buffer = ByteArray(128 * 1024)
                    var total = 0L
                    while (true) {
                        val read = src.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > 512L * 1024 * 1024) {
                            file.delete()
                            LogBus.log("图片文件超过 512 MiB，已跳过")
                            toast("图片太大，已跳过")
                            return null
                        }
                        dst.write(buffer, 0, read)
                    }
                }
            }
            file
        } catch (t: Throwable) {
            file.delete()
            FaultJournal.record("clipboard_read_failed")
            LogBus.log("读取图片失败：" + t.javaClass.simpleName)
            null
        }
    }

    private fun isOwnImageUri(uri: Uri): Boolean {
        return isOwnImageUri(uri.authority, uri.path, context.packageName)
    }

    private fun isImageUri(uri: Uri): Boolean {
        if (!isLocalMediaScheme(uri.scheme)) return false
        val type = try {
            context.contentResolver.getType(uri)
        } catch (_: Throwable) {
            null
        }
        if (type?.startsWith("image/", ignoreCase = true) == true) return true
        if (type == null || type.equals("application/octet-stream", ignoreCase = true)) {
            return hasImageExtension(uri.path ?: uri.toString())
        }
        return false
    }

    fun writeText(text: String): Boolean {
        return try {
            // Record echo marker before setPrimaryClip so immediate shell/shizuku callbacks see it.
            markWritten(hashText(text))
            clipboard.setPrimaryClip(ClipData.newPlainText("cliprelay", text))
            true
        } catch (t: Throwable) {
            FaultJournal.record("clipboard_write_failed")
            LogBus.log("写入文本失败：" + t.javaClass.simpleName)
            false
        }
    }

    fun writeImage(bytes: ByteArray, mime: String = "image/png"): Boolean {
        var tempFile: File? = null
        return try {
            val (outBytes, outExt) = prepareIncomingImageForClipboard(bytes, mime)
            val stamp = "${System.currentTimeMillis()}-${incomingSeq.incrementAndGet()}"
            val tmp = File(context.cacheDir, "$INCOMING_IMAGE_PREFIX-$stamp.$outExt.tmp")
            tempFile = tmp
            val targetFile = File(context.cacheDir, "$INCOMING_IMAGE_PREFIX-$stamp.$outExt")
            tmp.writeBytes(outBytes)
            val file = if (tmp.renameTo(targetFile)) {
                tempFile = null
                targetFile
            } else {
                tmp.delete()
                tempFile = null
                targetFile.writeBytes(outBytes)
                targetFile
            }
            pruneIncomingImages(keep = file)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            // Record echo marker before setPrimaryClip so immediate callbacks cannot race ahead.
            markWritten(hashBytes("image", bytes))
            clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "cliprelay", uri))
            true
        } catch (t: Throwable) {
            tempFile?.delete()
            FaultJournal.record("clipboard_write_failed")
            LogBus.log("写入图片失败：" + t.javaClass.simpleName)
            false
        }
    }

    private fun prepareIncomingImageForClipboard(bytes: ByteArray, mime: String): Pair<ByteArray, String> {
        val lower = mime.lowercase()
        if (lower == "image/webp") {
            val converted = convertWebpToPng(bytes)
            if (converted != null) return converted to "png"
            return bytes to "webp"
        }
        val ext = when (lower) {
            "image/jpeg", "image/jpg" -> "jpg"
            else -> "png"
        }
        return bytes to ext
    }

    private fun convertWebpToPng(bytes: ByteArray): ByteArray? {
        return try {
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            try {
                ByteArrayOutputStream().use { out ->
                    if (!decoded.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
                    out.toByteArray().takeIf { it.isNotEmpty() }
                }
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun pruneIncomingImages(keep: File) {
        try {
            val files = context.cacheDir.listFiles { f ->
                f.isFile && f.name.startsWith(INCOMING_IMAGE_PREFIX) && f != keep
            } ?: return
            files.sortByDescending { it.lastModified() }
            for (i in (MAX_CACHED_INCOMING_IMAGES - 1) until files.size) {
                files[i].delete()
            }
        } catch (_: Throwable) {
            // best-effort cleanup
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

    companion object {
        const val MAX_PAYLOAD_BYTES = 2 * 1024 * 1024
        private const val INCOMING_IMAGE_PREFIX = "cliprelay-incoming"
        private const val MAX_CACHED_INCOMING_IMAGES = 5
        private val incomingSeq = java.util.concurrent.atomic.AtomicInteger(0)
        private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif")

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

        fun isOwnImageUri(authority: String?, path: String?, packageName: String): Boolean {
            if (authority != "$packageName.fileprovider") return false
            val fileName = path?.substringAfterLast('/') ?: return false
            return fileName.startsWith("$INCOMING_IMAGE_PREFIX.") ||
                fileName.startsWith("$INCOMING_IMAGE_PREFIX-")
        }

        fun isLocalMediaScheme(scheme: String?): Boolean {
            return scheme.equals("content", ignoreCase = true) || scheme.equals("file", ignoreCase = true)
        }

        fun hasImageExtension(pathOrUri: String?): Boolean {
            if (pathOrUri.isNullOrBlank()) return false
            val clean = pathOrUri.substringBefore('?').substringBefore('#')
            val dot = clean.lastIndexOf('.')
            if (dot < 0 || dot == clean.lastIndex) return false
            val ext = clean.substring(dot + 1).lowercase()
            return ext in imageExtensions
        }

        fun isSensitiveDescription(description: ClipDescription?): Boolean {
            val extras = description?.extras ?: return false
            return extras.getBoolean(SensitiveClipPolicy.EXTRA_IS_SENSITIVE, false)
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
