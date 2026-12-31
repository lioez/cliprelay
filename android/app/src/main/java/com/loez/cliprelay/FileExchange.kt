package com.loez.cliprelay

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val BLOCK = Lan2.DEFAULT_BLOCK_SIZE
private const val IO_BUF = 512 * 1024
private const val SOCKET_BUF = 1024 * 1024
private const val HEARTBEAT_INTERVAL_MS = 30_000L
private const val PROGRESS_INTERVAL_MS = 100L

private val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).followRedirects(false).build()
private val hexId = Regex("[a-f0-9]{32}")
private val secureRng = SecureRandom()

internal data class TransferProgress(
    val phase: String,      // prep | wait | transfer | verify | save | done
    val route: String,      // lan2 | lan | relay | ""
    val bytes: Long,
    val total: Long,
    val bps: Long,
    val etaSec: Long,
    val detail: String,
)

internal data class ReceiveResult(
    val cacheFile: File?,
    val wroteDirect: Boolean,
    val route: String,
    val bytes: Long,
)

internal data class SendResult(
    val route: String,
    val bytes: Long,
)

internal class TransferFailure(val reason: String) : IOException(reason)

internal class SaveLocationFailure(val reason: String) : IOException(reason)

/** Computes a bounded ACK wait budget proportional to file size for slow final saves. */
internal fun ackWaitBudgetMs(sizeBytes: Long): Long {
    val safeSize = sizeBytes.coerceAtLeast(0L)
    val extraMs = (safeSize / (8L * 1024L * 1024L)) * 1_000L
    return (30_000L + extraMs).coerceIn(30_000L, 180_000L)
}

internal fun localAddress(): Inet4Address? {
    val ifaces = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
        .filter { it.isUp && !it.isLoopback }
    fun pick(prefixes: List<String>): Inet4Address? = ifaces
        .filter { iface -> prefixes.any { iface.name.startsWith(it) } }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }
    // Prefer station Wi-Fi / Ethernet; fall back to hotspot / USB tethering only if needed.
    return pick(listOf("wlan", "eth")) ?: pick(listOf("ap", "swlan", "rndis"))
}

private fun tuneSocket(socket: Socket) {
    runCatching { socket.tcpNoDelay = true }
    runCatching { socket.sendBufferSize = SOCKET_BUF }
    runCatching { socket.receiveBufferSize = SOCKET_BUF }
}

private fun readExact(input: InputStream, buf: ByteArray, offset: Int = 0, len: Int = buf.size) {
    var pos = 0
    while (pos < len) {
        val n = input.read(buf, offset + pos, len - pos)
        if (n < 0) throw EOFException("connection closed")
        pos += n
    }
}

private fun InputStream.limitedLineBytes(max: Int): String {
    val out = ByteArrayOutputStream(minOf(max, 8192))
    var count = 0
    while (count < max) {
        val b = read()
        if (b == 10) return out.toString(Charsets.UTF_8.name())
        if (b < 0) break
        out.write(b)
        count++
    }
    throw IOException("invalid frame")
}

private fun emitProgress(
    phase: String,
    route: String,
    bytes: Long,
    total: Long,
    startedMs: Long,
    detail: String,
    cb: (TransferProgress) -> Unit,
) {
    val elapsedS = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L) / 1000.0
    val bps = if (elapsedS > 0.05 && bytes > 0) (bytes / elapsedS).toLong() else 0L
    val eta = if (bps > 0 && total > bytes) Math.ceil((total - bytes) / bps.toDouble()).toLong() else 0L
    cb(TransferProgress(phase, route, bytes, total, bps, eta, detail))
}

internal class FileExchange(private val context: Context, val config: AppConfig) {
    val me = config.token.split('.').getOrNull(2).orEmpty()
    private val key by lazy { ClipCrypto.deriveKey(config.passphrase, "transfer-v1/" + checkNotNull(config.managedRoomId)) }

    private fun seal(value: JSONObject): String {
        val blob = ClipCrypto.seal(key, PayloadCodec.encode(ClipPayload.Text(value.toString())))
        return JSONObject().put("n", blob.n).put("c", blob.c).toString()
    }

    private fun open(text: String): JSONObject {
        val blob = JSONObject(text)
        val plain = checkNotNull(ClipCrypto.open(key, Blob(blob.getString("n"), blob.getString("c"))))
        return JSONObject((PayloadCodec.decode(plain) as ClipPayload.Text).t)
    }

    private fun call(op: String, id: String = "", body: JSONObject = JSONObject()): JSONObject {
        val store = ConfigStore(context)
        check(store.transfersEnabled && config == store.load())
        val req = Request.Builder().url(ManagedRooms.endpoint(config) + "/v2/transfers")
            .header("Authorization", "Bearer " + config.token)
            .post(body.put("op", op).put("id", id).toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use {
            if (!it.isSuccessful) throw ManagedRooms.Rejected(it.code)
            val reader = checkNotNull(it.body).source()
            check(!reader.request(3_000_001))
            return JSONObject(reader.readUtf8())
        }
    }

    fun pending(): Set<String> {
        val rows = call("pending").getJSONArray("ids")
        return (0 until rows.length()).map { rows.getString(it) }.toSet()
    }

    fun inbox(): List<JSONObject> {
        val entries = call("list").getJSONArray("items")
        return (0 until entries.length()).mapNotNull { n ->
            val row = entries.getJSONObject(n)
            runCatching {
                val v = open(row.getString("meta"))
                check(hexId.matches(v.getString("id")) && v.getInt("index") == -1)
                check(listOf("id", "from", "to").all { row.getString(it) == v.getString(it) })
                check(v.getLong("size") >= 0 && v.has("name") && v.has("device"))
                v
            }.getOrNull()
        }
    }

    fun cancel(id: String) {
        call("cancel", id)
    }

    private fun envelope(id: String, to: String, index: Long = -1) = JSONObject()
        .put("id", id).put("from", me).put("to", to).put("index", index)

    fun shareReport() {
        val id = Wire.randomId()
        val text = Trace.report() + "\n" + FaultJournal.localLines().takeLast(70).joinToString("\n")
        val meta = envelope(id, "").put("device", config.device).put("time", Wire.nowMs())
            .put("name", "ClipRelay-diagnostics.txt").put("size", text.toByteArray().size).put("report", text)
        call("report", id, JSONObject().put("meta", seal(meta)))
    }

    private suspend fun hashUri(uri: Uri): Pair<Long, String> {
        val hash = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val buf = ByteArray(256 * 1024)
        checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
                total += n
            }
        }
        return total to ClipCrypto.hex(hash.digest())
    }

    private fun openAtOffset(uri: Uri, offset: Long): CloseableInput {
        if (offset > 0) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            if (pfd != null) {
                val fis = FileInputStream(pfd.fileDescriptor)
                try {
                    val ch: FileChannel = fis.channel
                    ch.position(offset)
                    return CloseableInput(fis) { runCatching { fis.close() }; runCatching { pfd.close() } }
                } catch (_: Exception) {
                    runCatching { fis.close() }
                    runCatching { pfd.close() }
                }
            }
        }
        val input = checkNotNull(context.contentResolver.openInputStream(uri))
        if (offset > 0) {
            var remaining = offset
            val skipBuf = ByteArray(64 * 1024)
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                } else {
                    val n = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                    if (n < 0) throw EOFException("source shorter than resume offset")
                    remaining -= n
                }
            }
        }
        return CloseableInput(input) { runCatching { input.close() } }
    }

    private class CloseableInput(val stream: InputStream, private val closer: () -> Unit) : Closeable {
        override fun close() = closer()
    }

    suspend fun send(uri: Uri, to: String, onProgress: (TransferProgress) -> Unit): SendResult {
        require(uri.scheme == "content" && to != me && hexId.matches(to))
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "File"
        val id = Wire.randomId()
        var offered = false
        try {
            val prepStart = SystemClock.elapsedRealtime()
            emitProgress("prep", "", 0, 0, prepStart, "正在校验原文件…", onProgress)
            // Zero full-file temp copy to cacheDir! Single sequential hash pass.
            val (size, sha) = hashUri(uri)
            val cap = Wire.randomId()
            val capRaw = ClipCrypto.unhex(cap)
            val meta = envelope(id, to).put("name", name.take(200)).put("size", size)
                .put("device", config.device).put("time", Wire.nowMs()).put("sha", sha)
            val listener = runCatching {
                localAddress()?.let { ServerSocket(0, 4, it).apply { soTimeout = 350 } }
            }.getOrNull()

            listener.use { server ->
                if (server != null) {
                    meta.put("host", server.inetAddress.hostAddress)
                        .put("port", server.localPort)
                        .put("cap", cap)
                        .put("lan2", 1)
                }
                call("offer", id, JSONObject().put("to", to).put("meta", seal(meta)))
                offered = true
                emitProgress("wait", "", 0, size, SystemClock.elapsedRealtime(), "等待对方确认接收（请保持此页面）", onProgress)

                // Phase 1: poll status only while waiting for route choice.
                val waitStart = SystemClock.elapsedRealtime()
                val route = run {
                    while (SystemClock.elapsedRealtime() - waitStart < 600_000L) {
                        currentCoroutineContext().ensureActive()
                        val state = call("status", id)
                        if (state.optBoolean("done")) {
                            emitProgress("done", "", size, size, SystemClock.elapsedRealtime(), "对方已接收文件", onProgress)
                            return SendResult(route = "", bytes = size)
                        }
                        when (state.optString("route")) {
                            "lan" -> return@run "lan"
                            "relay" -> return@run "relay"
                            else -> withTimeoutOrNull(650) {
                                TransferEvents.flow.first { it.id == id || it.event == "sync" }
                            }
                        }
                    }
                    throw TransferFailure("等待对方确认超时")
                }

                if (route == "lan") {
                    val srv = server ?: throw TransferFailure("本机局域网监听不可用")
                    val remoteDone = AtomicBoolean(false)
                    val remoteGone = AtomicBoolean(false)
                    val hbScope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
                    val hbJob = hbScope.launch(Dispatchers.IO) {
                        while (isActive) {
                            delay(HEARTBEAT_INTERVAL_MS)
                            runCatching {
                                val st = call("status", id)
                                if (st.optBoolean("done")) {
                                    remoteDone.set(true)
                                    return@launch
                                }
                                if (st.optString("route") != "lan") {
                                    remoteGone.set(true)
                                    return@launch
                                }
                            }
                        }
                    }
                    val actualRoute = try {
                        serveLan(srv, uri, size, id, to, cap, capRaw, remoteDone, remoteGone, onProgress)
                    } finally {
                        hbJob.cancel()
                        hbScope.cancel()
                    }
                    return SendResult(route = actualRoute, bytes = size)
                }

                // Phase 2b: legacy relay route (unchanged wire format for server v0.2.13+).
                sendRelay(uri, size, id, to, onProgress)
                return SendResult(route = "relay", bytes = size)
            }
        } catch (e: CancellationException) {
            if (offered) runCatching { cancel(id) }
            throw e
        } catch (e: Exception) {
            if (offered) runCatching { cancel(id) }
            throw e
        }
    }

    private suspend fun serveLan(
        server: ServerSocket,
        uri: Uri,
        size: Long,
        id: String,
        to: String,
        cap: String,
        capRaw: ByteArray,
        remoteDone: AtomicBoolean,
        remoteGone: AtomicBoolean,
        onProgress: (TransferProgress) -> Unit,
    ): String {
        var lastActivity = SystemClock.elapsedRealtime()
        var v1Started = 0L
        var badHandshakes = 0
        while (SystemClock.elapsedRealtime() - lastActivity < 600_000L) {
            currentCoroutineContext().ensureActive()
            if (remoteDone.get()) {
                emitProgress("done", "lan", size, size, SystemClock.elapsedRealtime(), "局域网发送完成", onProgress)
                return "lan"
            }
            if (remoteGone.get()) {
                throw TransferFailure("对方已取消或传输已失效")
            }
            val socket = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            }
            socket.use { sock ->
                tuneSocket(sock)
                sock.soTimeout = 5_000
                val rawIn = BufferedInputStream(sock.getInputStream(), 8192)
                val first4 = ByteArray(4)
                try {
                    readExact(rawIn, first4)
                } catch (_: Exception) {
                    return@use
                }
                if (first4.contentEquals(Lan2.MAGIC)) {
                    val body = ByteArray(Lan2.HANDSHAKE_LEN - 4)
                    try {
                        readExact(rawIn, body)
                    } catch (_: Exception) {
                        badHandshakes++
                        if (badHandshakes >= 16) throw TransferFailure("局域网收到过多无效连接")
                        return@use
                    }
                    val bb = ByteBuffer.wrap(body)
                    val gotCap = ByteArray(16)
                    bb.get(gotCap)
                    val startBlock = bb.long
                    val blockSize = bb.int
                    val clientNonce = ByteArray(12)
                    bb.get(clientNonce)
                    val validBlockSize = blockSize in Lan2.MIN_BLOCK_SIZE..Lan2.MAX_BLOCK_SIZE
                    if (!validBlockSize || !Lan2.constantTimeEquals(gotCap, capRaw)) {
                        badHandshakes++
                        if (badHandshakes >= 16) throw TransferFailure("局域网收到过多未授权连接")
                        return@use
                    }
                    sendLan2Stream(sock, uri, size, id, to, capRaw, startBlock, blockSize, clientNonce, onProgress)
                    return "lan2"
                }
                // Legacy v1 single-block ASCII fallback
                val tail = try {
                    rawIn.limitedLineBytes(100)
                } catch (_: Exception) {
                    return@use
                }
                val line = String(first4, Charsets.UTF_8) + tail
                if (!line.startsWith("$cap ")) return@use
                val index = line.substringAfter(' ').trim().toLongOrNull() ?: return@use
                if (index < 0 || index >= (size + BLOCK - 1) / BLOCK) return@use
                if (v1Started == 0L) v1Started = SystemClock.elapsedRealtime()
                val want = minOf(BLOCK.toLong(), size - index * BLOCK).toInt()
                val bytes = ByteArray(want)
                openAtOffset(uri, index * BLOCK).use { src ->
                    readExact(src.stream, bytes, 0, want)
                }
                val data = seal(envelope(id, to, index).put("data", Base64.getEncoder().encodeToString(bytes)))
                sock.getOutputStream().write((data + "\n").toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
                lastActivity = SystemClock.elapsedRealtime()
                val done = minOf(size, index * BLOCK + want)
                emitProgress("transfer", "lan", done, size, v1Started, "局域网兼容发送（旧版对端）", onProgress)
            }
        }
        throw TransferFailure("局域网发送超时")
    }

    private suspend fun sendLan2Stream(
        sock: Socket,
        uri: Uri,
        size: Long,
        id: String,
        to: String,
        capRaw: ByteArray,
        startBlock: Long,
        blockSize: Int,
        clientNonce: ByteArray,
        onProgress: (TransferProgress) -> Unit,
    ) {
        val totalBlocks = if (size == 0L) 0L else ((size - 1) / blockSize) + 1
        if (startBlock < 0 || startBlock > totalBlocks || (size % blockSize != 0L && startBlock == totalBlocks)) {
            throw TransferFailure("断点偏移超出文件大小")
        }

        val idRaw = ClipCrypto.unhex(id)
        val fromRaw = ClipCrypto.unhex(me)
        val toRaw = ClipCrypto.unhex(to)
        val sk = Lan2.deriveSessionKey(key, idRaw, fromRaw, toRaw, capRaw, clientNonce)

        val out = BufferedOutputStream(sock.getOutputStream(), IO_BUF)
        val plain = ByteArray(blockSize)
        var offset = startBlock * blockSize
        var seq = 0L
        val started = SystemClock.elapsedRealtime()
        var lastEmit = 0L
        emitProgress("transfer", "lan2", offset, size, started, "局域网加密直连发送", onProgress)

        openAtOffset(uri, offset).use { src ->
            val input = BufferedInputStream(src.stream, IO_BUF)
            while (offset < size) {
                currentCoroutineContext().ensureActive()
                val want = minOf(blockSize.toLong(), size - offset).toInt()
                readExact(input, plain, 0, want)
                val blockIndex = startBlock + seq
                val nonce = Lan2.frameNonce(seq)
                val aad = Lan2.frameAad(idRaw, fromRaw, toRaw, blockIndex, Lan2.FRAME_DATA, seq)
                val ct = ClipCrypto.sealAead12(sk, nonce, aad, plain, 0, want)
                out.write(Lan2.encodeHeader(Lan2.FRAME_DATA, seq, ct.size))
                out.write(ct)
                offset += want
                seq++
                val now = SystemClock.elapsedRealtime()
                if (offset >= size || now - lastEmit >= PROGRESS_INTERVAL_MS) {
                    lastEmit = now
                    emitProgress("transfer", "lan2", offset, size, started, "局域网加密直连发送", onProgress)
                }
            }
        }

        val eofAad = Lan2.frameAad(idRaw, fromRaw, toRaw, totalBlocks, Lan2.FRAME_EOF, seq)
        val eofCt = ClipCrypto.sealAead12(sk, Lan2.frameNonce(seq), eofAad, ByteArray(0))
        out.write(Lan2.encodeHeader(Lan2.FRAME_EOF, seq, eofCt.size))
        out.write(eofCt)
        out.flush()

        emitProgress("verify", "lan2", size, size, started, "等待对方校验与保存完成…", onProgress)
        val budgetMs = ackWaitBudgetMs(size)
        val waitStart = SystemClock.elapsedRealtime()
        sock.soTimeout = 1_000
        val input = sock.getInputStream()
        var ack = -2
        while (SystemClock.elapsedRealtime() - waitStart < budgetMs) {
            currentCoroutineContext().ensureActive()
            try {
                ack = input.read()
                break
            } catch (_: SocketTimeoutException) {
                continue
            }
        }
        if (ack != Lan2.ACK_OK) {
            // Do not blindly report failure or trigger resend if the peer already finished saving.
            val doneOnRelay = runCatching { call("status", id).optBoolean("done") }.getOrDefault(false)
            if (doneOnRelay) {
                emitProgress("done", "lan2", size, size, started, "对方已完成接收并保存", onProgress)
                return
            }
            throw TransferFailure("未收到对端最终保存确认，请先确认对方是否已收到文件，避免重复发送")
        }
        emitProgress("done", "lan2", size, size, started, "局域网加密发送完成", onProgress)
    }

    private suspend fun sendRelay(
        uri: Uri,
        size: Long,
        id: String,
        to: String,
        onProgress: (TransferProgress) -> Unit,
    ) {
        val started = SystemClock.elapsedRealtime()
        var lastActivity = started
        var lastEmit = 0L
        val buf = ByteArray(BLOCK)
        emitProgress("transfer", "relay", 0, size, started, "公网中转发送", onProgress)
        while (SystemClock.elapsedRealtime() - lastActivity < 600_000L) {
            currentCoroutineContext().ensureActive()
            val state = call("status", id)
            if (state.optBoolean("done")) {
                emitProgress("done", "relay", size, size, started, "中转发送完成", onProgress)
                return
            }
            if (state.optString("route") != "relay" || !state.optBoolean("ready")) {
                delay(80)
                continue
            }
            val index = state.getLong("index")
            if (index < 0 || index >= (size + BLOCK - 1) / BLOCK) {
                delay(80)
                continue
            }
            val want = minOf(BLOCK.toLong(), size - index * BLOCK).toInt()
            openAtOffset(uri, index * BLOCK).use { src ->
                readExact(src.stream, buf, 0, want)
            }
            val slice = if (want == buf.size) buf else buf.copyOf(want)
            val data = seal(envelope(id, to, index).put("data", Base64.getEncoder().encodeToString(slice)))
            call("put", id, JSONObject().put("index", index).put("data", data))
            lastActivity = SystemClock.elapsedRealtime()
            val done = minOf(size, index * BLOCK + want)
            val now = SystemClock.elapsedRealtime()
            if (done >= size || now - lastEmit >= PROGRESS_INTERVAL_MS) {
                lastEmit = now
                emitProgress("transfer", "relay", done, size, started, "公网中转发送", onProgress)
            }
        }
        throw TransferFailure("中转发送超时")
    }

    /**
     * Receives an incoming file. When [openDirectOutput] is provided and there
     * is no existing partial download (`start == 0`), data is streamed directly
     * into the SAF target with inline SHA-256 verification (zero extra disk
     * copy or re-read). On failure or checksum mismatch, [cleanupDirectOutput]
     * is invoked to remove the partial document.
     *
     * Returns `true` when the file was already written directly via
     * [openDirectOutput], or `false` when it resides in the returned cache file.
     */
    suspend fun receive(
        v: JSONObject,
        lan: Boolean,
        openDirectOutput: (() -> OutputStream)? = null,
        cleanupDirectOutput: (() -> Boolean)? = null,
        persistFromCache: ((File) -> Unit)? = null,
        onProgress: (TransferProgress) -> Unit,
    ): ReceiveResult {
        val id = v.getString("id")
        require(hexId.matches(id))
        val partFile = File(context.cacheDir, "in-$id.part")
        if (v.getString("to").isEmpty()) {
            partFile.writeText(v.getString("report"))
            return ReceiveResult(cacheFile = partFile, wroteDirect = false, route = "relay", bytes = partFile.length())
        }
        val size = v.getLong("size")
        val useLan2 = lan && v.optInt("lan2", 0) == 1
        val hasExistingPart = partFile.exists() && partFile.length() >= BLOCK
        val start = if (hasExistingPart) minOf(partFile.length(), size) / BLOCK else 0L
        val directStreamMode = (start == 0L && openDirectOutput != null && useLan2)

        val host = if (lan) {
            val ip = v.optString("host")
            if (!ip.matches(Regex("[0-9.]{7,15}")) || v.optInt("port", -1) !in 1024..65535 || !hexId.matches(v.optString("cap"))) {
                throw TransferFailure("对端未提供有效的局域网地址")
            }
            val addr = InetAddress.getByName(ip)
            if (addr !is Inet4Address || !addr.isSiteLocalAddress) throw TransferFailure("对端地址不属于私网")
            addr
        } else null

        call("accept", id, JSONObject().put("route", if (lan) "lan" else "relay").put("start", start))

        val hash = MessageDigest.getInstance("SHA-256")
        if (!directStreamMode && start > 0) {
            emitProgress("prep", if (lan) "lan" else "relay", 0, size, SystemClock.elapsedRealtime(), "正在校验已有断点…", onProgress)
            RandomAccessFile(partFile, "rw").use { raf ->
                raf.setLength(start * BLOCK)
                raf.seek(0)
                val buf = ByteArray(256 * 1024)
                var rem = start * BLOCK
                while (rem > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (n < 0) break
                    hash.update(buf, 0, n)
                    rem -= n
                }
            }
        }

        if (directStreamMode) {
            // Connect over LAN FIRST before creating/opening the destination SAF document.
            Socket().use { sock ->
                connectLan(sock, checkNotNull(host), v.getInt("port"))
                var outputOpened = false
                try {
                    val rawOut = checkNotNull(openDirectOutput).invoke()
                    outputOpened = true
                    BufferedOutputStream(rawOut, IO_BUF).use { out ->
                        receiveLan2Stream(sock, out, hash, v, size, 0L, onProgress)
                        emitProgress("verify", "lan2", size, size, SystemClock.elapsedRealtime(), "正在校验完整性…", onProgress)
                        if (ClipCrypto.hex(hash.digest()) != v.getString("sha")) {
                            throw TransferFailure("HASH_MISMATCH")
                        }
                        out.flush()
                    }
                    // Send fast ACK only after the SAF OutputStream has been flushed and closed without error.
                    runCatching {
                        sock.getOutputStream().write(Lan2.ACK_OK)
                        sock.getOutputStream().flush()
                    }
                    emitProgress("done", "lan2", size, size, SystemClock.elapsedRealtime(), "局域网接收完成", onProgress)
                    return ReceiveResult(cacheFile = null, wroteDirect = true, route = "lan2", bytes = size)
                } catch (e: Exception) {
                    val cleaned = if (outputOpened && cleanupDirectOutput != null) {
                        runCatching { cleanupDirectOutput.invoke() }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (e is TransferFailure && e.reason == "HASH_MISMATCH") {
                        throw TransferFailure(
                            if (cleaned) "文件 SHA-256 校验失败，已删除损坏文件"
                            else "文件 SHA-256 校验失败，未能自动清理，请检查保存位置"
                        )
                    }
                    if (outputOpened && e !is CancellationException && e !is TransferFailure && e !is SaveLocationFailure) {
                        throw SaveLocationFailure(
                            if (cleaned) "保存文件失败（已清理未完成文件）：${e.message ?: "请检查存储空间或权限"}"
                            else "保存文件失败（请检查保存位置是否残留未完成文件）：${e.message ?: "请检查存储空间或权限"}"
                        )
                    }
                    throw e
                }
            }
        }

        // Resumable / relay / legacy v1 path writing to cacheDir/.part with inline SHA-256.
        val finalRoute = if (useLan2) "lan2" else if (lan) "lan" else "relay"
        var persistedInCallback = false
        RandomAccessFile(partFile, "rw").use { raf ->
            raf.setLength(start * BLOCK)
            raf.seek(start * BLOCK)
            val rafOut = BufferedOutputStream(object : OutputStream() {
                override fun write(b: Int) = raf.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = raf.write(b, off, len)
            }, IO_BUF)

            if (useLan2) {
                Socket().use { sock ->
                    connectLan(sock, checkNotNull(host), v.getInt("port"))
                    receiveLan2Stream(sock, rafOut, hash, v, size, start, onProgress)
                    rafOut.flush()
                    emitProgress("verify", "lan2", size, size, SystemClock.elapsedRealtime(), "正在校验完整性…", onProgress)
                    if (ClipCrypto.hex(hash.digest()) != v.getString("sha")) {
                        partFile.delete()
                        throw TransferFailure("文件 SHA-256 校验失败，已删除损坏文件")
                    }
                    raf.fd.sync()
                    // Copy & finalize into the user's destination BEFORE sending ACK_OK!
                    if (persistFromCache != null) {
                        emitProgress("save", "lan2", size, size, SystemClock.elapsedRealtime(), "正在保存到目标位置…", onProgress)
                        persistFromCache(partFile)
                        persistedInCallback = true
                    }
                    runCatching {
                        sock.getOutputStream().write(Lan2.ACK_OK)
                        sock.getOutputStream().flush()
                    }
                }
            } else {
                val started = SystemClock.elapsedRealtime()
                var lastEmit = 0L
                var index = start
                var written = start * BLOCK
                while (written < size) {
                    currentCoroutineContext().ensureActive()
                    val data = if (host != null) Socket().use { socket ->
                        connectLan(socket, host, v.getInt("port"))
                        socket.soTimeout = 12_000
                        socket.getOutputStream().write((v.getString("cap") + " " + index + "\n").toByteArray(Charsets.UTF_8))
                        BufferedInputStream(socket.getInputStream(), 64 * 1024).limitedLineBytes(1_000_000)
                    } else withTimeout(30_000) {
                        var s: String? = null
                        while (s == null) {
                            val row = call("get", id, JSONObject().put("index", index))
                            if (!row.isNull("data")) s = row.getString("data") else delay(80)
                        }
                        s
                    }
                    val part = open(data)
                    check(
                        part.getLong("index") == index && part.getString("to") == me &&
                            part.getString("from") == v.getString("from") && part.getString("id") == id
                    )
                    val bytes = Base64.getDecoder().decode(part.getString("data"))
                    check(bytes.size.toLong() == minOf(BLOCK.toLong(), size - written))
                    rafOut.write(bytes)
                    hash.update(bytes)
                    written += bytes.size
                    index++
                    val now = SystemClock.elapsedRealtime()
                    if (written >= size || now - lastEmit >= PROGRESS_INTERVAL_MS) {
                        lastEmit = now
                        val label = if (lan) "局域网兼容接收（旧版对端）" else "公网中转接收"
                        emitProgress("transfer", finalRoute, written, size, started, label, onProgress)
                    }
                }
                rafOut.flush()
                emitProgress("verify", finalRoute, size, size, started, "正在校验完整性…", onProgress)
                if (ClipCrypto.hex(hash.digest()) != v.getString("sha")) {
                    partFile.delete()
                    throw TransferFailure("文件 SHA-256 校验失败，已删除损坏文件")
                }
                raf.fd.sync()
                if (persistFromCache != null) {
                    emitProgress("save", finalRoute, size, size, started, "正在保存到目标位置…", onProgress)
                    persistFromCache(partFile)
                    persistedInCallback = true
                }
            }
        }
        return if (persistedInCallback) {
            ReceiveResult(cacheFile = null, wroteDirect = true, route = finalRoute, bytes = size)
        } else {
            ReceiveResult(cacheFile = partFile, wroteDirect = false, route = finalRoute, bytes = size)
        }
    }

    private fun connectLan(sock: Socket, host: Inet4Address, port: Int) {
        tuneSocket(sock)
        try {
            sock.connect(InetSocketAddress(host, port), 4_000)
            sock.soTimeout = 15_000
        } catch (e: Exception) {
            throw TransferFailure("无法直连对端 ${host.hostAddress}:$port（可能不在同一网段或被防火墙拦截）")
        }
    }

    private suspend fun receiveLan2Stream(
        sock: Socket,
        out: OutputStream,
        hash: MessageDigest,
        v: JSONObject,
        size: Long,
        startBlock: Long,
        onProgress: (TransferProgress) -> Unit,
    ) {
        val idHex = v.getString("id")
        val fromHex = v.getString("from")
        val capHex = v.getString("cap")
        val idRaw = ClipCrypto.unhex(idHex)
        val fromRaw = ClipCrypto.unhex(fromHex)
        val toRaw = ClipCrypto.unhex(me)
        val capRaw = ClipCrypto.unhex(capHex)
        val clientNonce = ByteArray(12).also { secureRng.nextBytes(it) }

        sock.getOutputStream().write(Lan2.encodeHandshake(capRaw, startBlock, BLOCK, clientNonce))
        sock.getOutputStream().flush()

        val sk = Lan2.deriveSessionKey(key, idRaw, fromRaw, toRaw, capRaw, clientNonce)
        val input = BufferedInputStream(sock.getInputStream(), IO_BUF)
        val hdr = ByteArray(Lan2.HEADER_LEN)
        var ctBuf = ByteArray(BLOCK + Lan2.TAG_LEN)
        var received = startBlock * BLOCK
        val totalBlocks = if (size == 0L) 0L else (size + BLOCK - 1) / BLOCK
        var expectedSeq = 0L
        val started = SystemClock.elapsedRealtime()
        var lastEmit = 0L
        emitProgress("transfer", "lan2", received, size, started, "局域网加密直连接收", onProgress)

        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                readExact(input, hdr)
            } catch (e: Exception) {
                throw TransferFailure("局域网连接中断，请检查网络后重试")
            }
            val hb = ByteBuffer.wrap(hdr)
            val tag = hb.get()
            val seq = hb.long
            val ctLen = hb.int
            if (seq != expectedSeq) throw TransferFailure("局域网数据帧序号异常")

            when (tag) {
                Lan2.FRAME_DATA -> {
                    if (ctLen < Lan2.TAG_LEN || ctLen > BLOCK + Lan2.TAG_LEN) {
                        throw TransferFailure("局域网数据块长度超出限制")
                    }
                    if (ctBuf.size < ctLen) ctBuf = ByteArray(ctLen)
                    readExact(input, ctBuf, 0, ctLen)
                    val blockIndex = startBlock + seq
                    val aad = Lan2.frameAad(idRaw, fromRaw, toRaw, blockIndex, Lan2.FRAME_DATA, seq)
                    val plain = ClipCrypto.openAead12(sk, Lan2.frameNonce(seq), aad, ctBuf, 0, ctLen)
                        ?: throw TransferFailure("局域网数据块解密或校验失败")
                    val want = minOf(BLOCK.toLong(), size - received).toInt()
                    if (plain.size != want) throw TransferFailure("局域网数据块长度异常")
                    out.write(plain)
                    hash.update(plain)
                    received += plain.size
                    expectedSeq++
                    val now = SystemClock.elapsedRealtime()
                    if (received >= size || now - lastEmit >= PROGRESS_INTERVAL_MS) {
                        lastEmit = now
                        emitProgress("transfer", "lan2", received, size, started, "局域网加密直连接收", onProgress)
                    }
                }
                Lan2.FRAME_EOF -> {
                    if (ctLen != Lan2.TAG_LEN) throw TransferFailure("局域网结束帧无效")
                    readExact(input, ctBuf, 0, ctLen)
                    val aad = Lan2.frameAad(idRaw, fromRaw, toRaw, totalBlocks, Lan2.FRAME_EOF, seq)
                    val plain = ClipCrypto.openAead12(sk, Lan2.frameNonce(seq), aad, ctBuf, 0, ctLen)
                        ?: throw TransferFailure("局域网结束帧校验失败")
                    if (plain.isNotEmpty() || received != size) {
                        throw TransferFailure("接收字节数与原文件不一致")
                    }
                    return
                }
                Lan2.FRAME_ERR -> {
                    if (ctLen < Lan2.TAG_LEN || ctLen > Lan2.MAX_ERR_PAYLOAD + Lan2.TAG_LEN) {
                        throw TransferFailure("发送端中断传输")
                    }
                    readExact(input, ctBuf, 0, ctLen)
                    val aad = Lan2.frameAad(idRaw, fromRaw, toRaw, totalBlocks, Lan2.FRAME_ERR, seq)
                    val plain = ClipCrypto.openAead12(sk, Lan2.frameNonce(seq), aad, ctBuf, 0, ctLen)
                        ?: throw TransferFailure("发送端中断传输")
                    throw TransferFailure("发送端中断传输：" + String(plain, Charsets.UTF_8))
                }
                else -> throw TransferFailure("收到未知局域网帧类型")
            }
        }
    }

    /**
     * Reports transfer completion (`done`) with bounded retries.
     * Returns `true` if acknowledged (or already expired/closed on the relay),
     * `false` if the network remained unreachable so the UI can mark it pending-sync.
     */
    suspend fun complete(v: JSONObject): Boolean {
        if (v.optString("to").isEmpty()) return true
        return completeById(v.getString("id"))
    }

    suspend fun completeById(id: String): Boolean {
        val delays = longArrayOf(0L, 300L, 700L)
        for (waitMs in delays) {
            if (waitMs > 0L) delay(waitMs)
            try {
                call("done", id)
                return true
            } catch (e: ManagedRooms.Rejected) {
                if (e.status == 404 || e.status == 409) return true
            } catch (_: Exception) {
                // Retry bounded times before reporting pending-sync to the caller.
            }
        }
        return false
    }
}
