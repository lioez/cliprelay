package com.loez.cliprelay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class TempDeliveryStatus { SENDING, SENT, DELIVERED, FAILED, RECEIVED }

enum class TempUiPhase {
    IDLE,
    QR_REVIEW,
    HOST_CODE_WAITING,
    JOINING,
    CONFIRMING,
    CONNECTED,
    LOCKED,
    FROZEN,
    EXPIRED,
    ENDED,
    ERROR,
}

data class TempPendingJoin(
    val joinId: String,
    val guestPk: String,
    val deviceHint: String,
)

data class TempMessageItem(
    val id: String,
    val fromSelf: Boolean,
    val senderLabel: String,
    val timeMs: Long,
    val status: TempDeliveryStatus,
    val text: String? = null,
    val imageBytes: ByteArray? = null,
    val imageMime: String? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
) {
    val byteSize: Int
        get() = text?.toByteArray(StandardCharsets.UTF_8)?.size ?: (imageBytes?.size ?: 0)
}

data class TempUiState(
    val phase: TempUiPhase = TempUiPhase.IDLE,
    val role: TempProtocol.Role? = null,
    val serverOrigin: String = "",
    val foreignServerWarning: Boolean = false,
    val pendingQr: TempProtocol.QrInvite? = null,
    val preset: TempProtocol.Preset = TempProtocol.Preset.CUSTOM,
    val shortCode: String? = null,
    val pairExpiresAt: Long? = null,
    val pendingJoins: List<TempPendingJoin> = emptyList(),
    val sessionId: String? = null,
    val sessionExpiresAt: Long? = null,
    val confirmDeadline: Long? = null,
    val frozenUntil: Long? = null,
    val sas: String? = null,
    val userConfirmedSas: Boolean = false,
    val peerDevice: String = "对端浏览器",
    val canUnlock: Boolean = false,
    val messages: List<TempMessageItem> = emptyList(),
    val notice: String = "",
    val errorCode: String = "",
    val errorMessage: String = "",
    val endReason: String = "",
)

/**
 * Independent Android v3 temporary-session client (M3-1 / M3-3 / M3-4).
 *
 * Strictly isolated from RelayService:
 * - Zero shared keys, tokens, queues, or persistent storage.
 * - Never sends persistent v2 member credentials to a foreign server origin.
 * - Requires explicit manual 4-digit SAS confirmation before sending key_confirm.
 */
class TempSessionClient(private val deviceLabel: String) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(TempUiState())
    val state: StateFlow<TempUiState> = _state.asStateFlow()

    private val generation = AtomicInteger(0)
    private var pollJob: Job? = null
    private var ws: WebSocket? = null
    private var clockOffsetMs = 0L

    private var myKp: TempProtocol.KeyPair? = null
    private var derived: TempProtocol.DerivedKeys? = null
    private var pairId: String? = null
    private var pairToken: String? = null
    private var joinId: String? = null
    private var sessionId: String? = null
    private var sessionToken: String? = null
    private var peerKcVerified = false
    private var serverConnected = false
    private var userConfirmedSas = false
    private var sentConfirm = false

    fun nowMs(): Long = System.currentTimeMillis() + clockOffsetMs

    fun reviewQr(rawQr: String, configuredOrigin: String?) {
        val invite = TempProtocol.parseQrPayload(rawQr)
        if (invite == null) {
            _state.value = TempUiState(
                phase = TempUiPhase.ERROR,
                errorCode = "invalid_qr",
                errorMessage = "无法识别为有效的剪贴桥临时配对二维码。",
            )
            return
        }
        val normalizedCfg = configuredOrigin?.let { runCatching { TempProtocol.normalizeOrigin(it) }.getOrNull() }
        val isForeign = normalizedCfg != null && normalizedCfg != invite.server
        _state.value = TempUiState(
            phase = TempUiPhase.QR_REVIEW,
            role = TempProtocol.Role.HOST,
            serverOrigin = invite.server,
            foreignServerWarning = isForeign,
            pendingQr = invite,
            preset = TempProtocol.Preset.CUSTOM,
        )
    }

    /**
     * Approves a scanned QR invite. Sends [v2Bearer] ONLY if [invite.server]
     * matches [configuredOrigin] so persistent credentials never leak to strangers.
     */
    fun approveQr(
        invite: TempProtocol.QrInvite,
        preset: TempProtocol.Preset,
        durationMs: Long,
        explicitExpiresAt: Long?,
        configuredOrigin: String?,
        v2Bearer: String?,
    ) {
        resetInternal(TempUiPhase.CONFIRMING)
        val gen = generation.incrementAndGet()
        val normalizedCfg = configuredOrigin?.let { runCatching { TempProtocol.normalizeOrigin(it) }.getOrNull() }
        val authBearer = if (normalizedCfg == invite.server && !v2Bearer.isNullOrBlank()) v2Bearer else null

        scope.launch {
            try {
                val guestPk = TempProtocol.parseCanonicalBase64Url32(invite.guestPk, "guest_pk")
                val kp = TempProtocol.generateKeyPair()
                myKp = kp
                val finalExp = explicitExpiresAt ?: (nowMs() + durationMs)
                val th = TempProtocol.computeTranscriptHash(
                    invite.server,
                    invite.pairId,
                    kp.publicKey,
                    guestPk,
                    preset,
                    finalExp,
                )
                val keys = TempProtocol.deriveKeys(kp.privateKey, guestPk, th)
                val hostConfirm = TempProtocol.computeConfirmTag(keys.kConfirm, TempProtocol.Role.HOST, th)
                val body = JSONObject()
                    .put("pair_id", invite.pairId)
                    .put("host_pk", TempProtocol.bytesToBase64Url(kp.publicKey))
                    .put("host_confirm", TempProtocol.bytesToBase64Url(hostConfirm))
                    .put("preset", preset.wire)
                    .put("expires_at", finalExp)
                    .put("device_hint", deviceLabel)
                val (code, json) = postJson(invite.server, "/v3/temp/approve", authBearer, body)
                if (gen != generation.get()) return@launch
                if (code != 200) {
                    failTerminal(
                        TempUiPhase.ERROR,
                        json.optString("code", "approve_failed"),
                        json.optString("error", "批准失败（HTTP $code）"),
                    )
                    return@launch
                }
                derived = keys
                pairId = invite.pairId
                sessionId = json.getString("session_id")
                sessionToken = json.getString("host_token")
                _state.value = TempUiState(
                    phase = TempUiPhase.CONFIRMING,
                    role = TempProtocol.Role.HOST,
                    serverOrigin = invite.server,
                    preset = TempProtocol.Preset.fromWire(json.optString("preset", preset.wire)),
                    sessionId = sessionId,
                    sessionExpiresAt = json.optLong("expires_at", finalExp),
                    confirmDeadline = json.optLong("confirm_deadline", nowMs() + 60_000L),
                    sas = keys.sas,
                    peerDevice = "公共电脑网页",
                    canUnlock = true,
                )
                connectSessionWs(gen, invite.server, TempProtocol.Role.HOST, sessionId!!, sessionToken!!)
            } catch (t: Throwable) {
                if (gen == generation.get()) {
                    val hint = if (t is java.net.UnknownServiceException ||
                        t.message?.contains("CLEARTEXT", ignoreCase = true) == true
                    ) {
                        "Android 禁止明文 HTTP 连接。请使用 HTTPS 地址，或在隔离测试中改用 HTTPS。"
                    } else {
                        t.message ?: "连接失败"
                    }
                    failTerminal(TempUiPhase.ERROR, "network_error", hint)
                }
            }
        }
    }

    fun startHostCode(
        originRaw: String,
        preset: TempProtocol.Preset,
        durationMs: Long,
        explicitExpiresAt: Long?,
        configuredOrigin: String?,
        v2Bearer: String?,
    ) {
        val origin = runCatching { TempProtocol.normalizeOrigin(originRaw) }.getOrNull() ?: run {
            failTerminal(TempUiPhase.ERROR, "bad_server", "服务器地址无效")
            return
        }
        resetInternal(TempUiPhase.HOST_CODE_WAITING)
        val gen = generation.incrementAndGet()
        val normalizedCfg = configuredOrigin?.let { runCatching { TempProtocol.normalizeOrigin(it) }.getOrNull() }
        val authBearer = if (normalizedCfg == origin && !v2Bearer.isNullOrBlank()) v2Bearer else null

        scope.launch {
            try {
                val kp = TempProtocol.generateKeyPair()
                myKp = kp
                val body = JSONObject()
                    .put("mode", "host_code")
                    .put("host_pk", TempProtocol.bytesToBase64Url(kp.publicKey))
                    .put("preset", preset.wire)
                    .put("device_hint", deviceLabel)
                if (explicitExpiresAt != null) body.put("expires_at", explicitExpiresAt)
                else body.put("duration_ms", durationMs)

                val (code, json) = postJson(origin, "/v3/temp/pair", authBearer, body)
                if (gen != generation.get()) return@launch
                if (code != 200) {
                    failTerminal(
                        TempUiPhase.ERROR,
                        json.optString("code", "pair_failed"),
                        json.optString("error", "发起失败（HTTP $code）"),
                    )
                    return@launch
                }
                pairId = json.getString("pair_id")
                pairToken = json.getString("pair_token")
                _state.value = TempUiState(
                    phase = TempUiPhase.HOST_CODE_WAITING,
                    role = TempProtocol.Role.HOST,
                    serverOrigin = origin,
                    preset = preset,
                    shortCode = json.getString("short_code"),
                    pairExpiresAt = json.optLong("expires_at", nowMs() + 300_000L),
                    canUnlock = true,
                )
                startHostPolling(gen, origin)
            } catch (t: Throwable) {
                if (gen == generation.get()) {
                    val hint = if (t is java.net.UnknownServiceException ||
                        t.message?.contains("CLEARTEXT", ignoreCase = true) == true
                    ) {
                        "Android 禁止明文 HTTP 连接。请使用 HTTPS 地址，或在隔离测试中改用 HTTPS。"
                    } else {
                        t.message ?: "连接失败"
                    }
                    failTerminal(TempUiPhase.ERROR, "network_error", hint)
                }
            }
        }
    }

    fun approveHostJoin(
        join: TempPendingJoin,
        preset: TempProtocol.Preset,
        durationMs: Long,
        explicitExpiresAt: Long?,
        configuredOrigin: String?,
        v2Bearer: String?,
    ) {
        val origin = _state.value.serverOrigin
        val pid = pairId ?: return
        val ptok = pairToken ?: return
        val kp = myKp ?: return
        val gen = generation.get()
        val normalizedCfg = configuredOrigin?.let { runCatching { TempProtocol.normalizeOrigin(it) }.getOrNull() }
        val authBearer = if (normalizedCfg == origin && !v2Bearer.isNullOrBlank()) v2Bearer else null

        scope.launch {
            try {
                val guestPk = TempProtocol.parseCanonicalBase64Url32(join.guestPk, "guest_pk")
                val finalExp = explicitExpiresAt ?: (nowMs() + durationMs)
                val th = TempProtocol.computeTranscriptHash(origin, pid, kp.publicKey, guestPk, preset, finalExp)
                val keys = TempProtocol.deriveKeys(kp.privateKey, guestPk, th)
                val hostConfirm = TempProtocol.computeConfirmTag(keys.kConfirm, TempProtocol.Role.HOST, th)
                val body = JSONObject()
                    .put("pair_id", pid)
                    .put("join_id", join.joinId)
                    .put("pair_token", ptok)
                    .put("host_pk", TempProtocol.bytesToBase64Url(kp.publicKey))
                    .put("host_confirm", TempProtocol.bytesToBase64Url(hostConfirm))
                    .put("preset", preset.wire)
                    .put("expires_at", finalExp)
                    .put("device_hint", deviceLabel)
                val (code, json) = postJson(origin, "/v3/temp/approve", authBearer, body)
                if (gen != generation.get()) return@launch
                if (code != 200) {
                    failTerminal(
                        TempUiPhase.ERROR,
                        json.optString("code", "approve_failed"),
                        json.optString("error", "批准失败（HTTP $code）"),
                    )
                    return@launch
                }
                pollJob?.cancel()
                derived = keys
                sessionId = json.getString("session_id")
                sessionToken = json.getString("host_token")
                _state.value = TempUiState(
                    phase = TempUiPhase.CONFIRMING,
                    role = TempProtocol.Role.HOST,
                    serverOrigin = origin,
                    preset = TempProtocol.Preset.fromWire(json.optString("preset", preset.wire)),
                    sessionId = sessionId,
                    sessionExpiresAt = json.optLong("expires_at", finalExp),
                    confirmDeadline = json.optLong("confirm_deadline", nowMs() + 60_000L),
                    sas = keys.sas,
                    peerDevice = join.deviceHint,
                    canUnlock = true,
                )
                connectSessionWs(gen, origin, TempProtocol.Role.HOST, sessionId!!, sessionToken!!)
            } catch (t: Throwable) {
                if (gen == generation.get()) {
                    val hint = if (t is java.net.UnknownServiceException ||
                        t.message?.contains("CLEARTEXT", ignoreCase = true) == true
                    ) {
                        "Android 禁止明文 HTTP 连接。请使用 HTTPS 地址，或在隔离测试中改用 HTTPS。"
                    } else {
                        t.message ?: "连接失败"
                    }
                    failTerminal(TempUiPhase.ERROR, "network_error", hint)
                }
            }
        }
    }

    fun joinShortCode(originRaw: String, rawCode: String) {
        val codeDigits = TempProtocol.normalizeShortCode(rawCode)
        if (!Regex("^\\d{6}$").matches(codeDigits)) {
            _state.value = _state.value.copy(errorCode = "invalid_short_code", errorMessage = "请输入 6 位数字连接码")
            return
        }
        val origin = runCatching { TempProtocol.normalizeOrigin(originRaw) }.getOrNull() ?: run {
            failTerminal(TempUiPhase.ERROR, "bad_server", "服务器地址无效")
            return
        }
        resetInternal(TempUiPhase.JOINING)
        val gen = generation.incrementAndGet()
        scope.launch {
            try {
                val kp = TempProtocol.generateKeyPair()
                myKp = kp
                val body = JSONObject()
                    .put("short_code", codeDigits)
                    .put("guest_pk", TempProtocol.bytesToBase64Url(kp.publicKey))
                    .put("device_hint", deviceLabel)
                val (code, json) = postJson(origin, "/v3/temp/join", null, body)
                if (gen != generation.get()) return@launch
                if (code != 200) {
                    failTerminal(
                        TempUiPhase.ERROR,
                        json.optString("code", "code_not_found"),
                        json.optString("error", "加入失败（HTTP $code）"),
                    )
                    return@launch
                }
                TempProtocol.parseCanonicalBase64Url32(json.getString("host_pk"), "host_pk")
                pairId = json.getString("pair_id")
                joinId = json.getString("join_id")
                pairToken = json.getString("pair_token")
                _state.value = TempUiState(
                    phase = TempUiPhase.JOINING,
                    role = TempProtocol.Role.GUEST,
                    serverOrigin = origin,
                    preset = TempProtocol.Preset.fromWire(json.optString("preset")),
                    pairExpiresAt = json.optLong("pair_expires_at", nowMs() + 300_000L),
                    canUnlock = false,
                )
                startGuestClaimPolling(gen, origin)
            } catch (t: Throwable) {
                if (gen == generation.get()) {
                    val hint = if (t is java.net.UnknownServiceException ||
                        t.message?.contains("CLEARTEXT", ignoreCase = true) == true
                    ) {
                        "Android 禁止明文 HTTP 连接。请使用 HTTPS 地址，或在隔离测试中改用 HTTPS。"
                    } else {
                        t.message ?: "连接失败"
                    }
                    failTerminal(TempUiPhase.ERROR, "network_error", hint)
                }
            }
        }
    }

    /** Manual 4-digit SAS confirmation before sending `key_confirm`. */
    fun confirmSasMatch() {
        val keys = derived ?: return
        val role = _state.value.role ?: return
        if (_state.value.phase != TempUiPhase.CONFIRMING) return
        userConfirmedSas = true
        sendKeyConfirm(keys, role)
        val nextPhase = if (serverConnected && peerKcVerified) TempUiPhase.CONNECTED else TempUiPhase.CONFIRMING
        _state.value = _state.value.copy(phase = nextPhase, userConfirmedSas = true)
    }

    fun rejectSasMismatch() {
        endSession("sas_mismatch")
    }

    private fun sendKeyConfirm(keys: TempProtocol.DerivedKeys, role: TempProtocol.Role) {
        val socket = ws ?: return
        val tag = TempProtocol.computeConfirmTag(keys.kConfirm, role, keys.th)
        val frame = JSONObject()
            .put("v", TempProtocol.VERSION)
            .put("type", "key_confirm")
            .put("tag", TempProtocol.bytesToBase64Url(tag))
        socket.send(frame.toString())
        sentConfirm = true
    }

    fun sendText(text: String) {
        val s = _state.value
        val keys = derived ?: return
        val role = s.role ?: return
        val sid = sessionId ?: return
        val socket = ws ?: return
        if (s.phase != TempUiPhase.CONNECTED || !peerKcVerified || !userConfirmedSas) return
        if (text.isBlank()) return
        try {
            val sealed = TempProtocol.sealTempMessage(
                if (role == TempProtocol.Role.HOST) keys.kH2G else keys.kG2H,
                sid,
                role,
                TempProtocol.ClipPayload.Text(text),
            )
            val msg = TempMessageItem(
                id = sealed.id,
                fromSelf = true,
                senderLabel = "本机手机",
                timeMs = nowMs(),
                status = TempDeliveryStatus.SENT,
                text = text,
            )
            appendMessage(msg)
            val frame = JSONObject()
                .put("v", TempProtocol.VERSION)
                .put("type", "msg")
                .put("id", sealed.id)
                .put("blob", JSONObject().put("n", sealed.blob.n).put("c", sealed.blob.c))
            socket.send(frame.toString())
        } catch (t: Throwable) {
            _state.value = _state.value.copy(notice = "发送失败：${t.message}")
        }
    }

    fun sendImage(bytes: ByteArray, declaredMime: String? = null) {
        val s = _state.value
        val keys = derived ?: return
        val role = s.role ?: return
        val sid = sessionId ?: return
        val socket = ws ?: return
        if (s.phase != TempUiPhase.CONNECTED || !peerKcVerified || !userConfirmedSas) return
        scope.launch {
            var sendBytes = bytes
            var info = TempProtocol.inspectImageBytes(sendBytes)
            var autoCompressed = false
            val estJsonLen = if (info != null) ((sendBytes.size + 2) / 3) * 4 + 128 else Int.MAX_VALUE
            if (info == null || (declaredMime != null && declaredMime != info.mime) || estJsonLen > TempProtocol.MAX_PLAINTEXT_BYTES) {
                val compressed = compressImageForTemp(sendBytes)
                if (compressed == null) {
                    _state.value = _state.value.copy(notice = "无法解码此图片或压缩后仍超过 2 MiB，已拒发")
                    return@launch
                }
                sendBytes = compressed
                info = TempProtocol.inspectImageBytes(sendBytes)
                autoCompressed = true
            }
            if (info == null) {
                _state.value = _state.value.copy(notice = "图片格式无效或超出限制，已拒发")
                return@launch
            }
            if (!autoCompressed && info.mime == "image/png" && !TempProtocol.verifyPngCrcAndZlib(sendBytes)) {
                _state.value = _state.value.copy(notice = "PNG 数据损坏，已拒发")
                return@launch
            }
            try {
                val b64 = ClipCrypto.b64(sendBytes)
                val sealed = TempProtocol.sealTempMessage(
                    if (role == TempProtocol.Role.HOST) keys.kH2G else keys.kG2H,
                    sid,
                    role,
                    TempProtocol.ClipPayload.Image(info.mime, info.width, info.height, b64),
                )
                appendMessage(
                    TempMessageItem(
                        id = sealed.id,
                        fromSelf = true,
                        senderLabel = "本机手机",
                        timeMs = nowMs(),
                        status = TempDeliveryStatus.SENT,
                        imageBytes = sendBytes,
                        imageMime = info.mime,
                        imageWidth = info.width,
                        imageHeight = info.height,
                    )
                )
                if (autoCompressed) {
                    _state.value = _state.value.copy(notice = "原图较大或为其他格式，已自动压缩至 ${sendBytes.size / 1024} KiB 后发送")
                }
                val frame = JSONObject()
                    .put("v", TempProtocol.VERSION)
                    .put("type", "msg")
                    .put("id", sealed.id)
                    .put("blob", JSONObject().put("n", sealed.blob.n).put("c", sealed.blob.c))
                socket.send(frame.toString())
            } catch (t: Throwable) {
                _state.value = _state.value.copy(notice = "图片超过 2 MiB 上限或发送失败")
            }
        }
    }

    private fun compressImageForTemp(raw: ByteArray): ByteArray? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
        try {
            val maxEdges = listOf(2048, 1600, 1280, 1024)
            val qualities = listOf(85, 75, 62, 48)
            for (edge in maxEdges) {
                val maxDim = maxOf(bmp.width, bmp.height)
                if (maxDim > edge) {
                    val scale = edge.toFloat() / maxDim.toFloat()
                    val scaled = android.graphics.Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * scale).toInt().coerceAtLeast(1),
                        (bmp.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                    if (scaled !== bmp) {
                        bmp.recycle()
                        bmp = scaled
                    }
                }
                for (q in qualities) {
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, out)
                    val candidate = out.toByteArray()
                    val jsonEst = ((candidate.size + 2) / 3) * 4 + 128
                    if (jsonEst <= TempProtocol.MAX_PLAINTEXT_BYTES) {
                        return candidate
                    }
                }
            }
            null
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    fun deleteMessage(id: String) {
        _state.value = _state.value.copy(messages = _state.value.messages.filterNot { it.id == id })
    }

    fun clearMessages() {
        _state.value = _state.value.copy(messages = emptyList(), notice = "已清空本机临时记录")
    }

    fun lockSession() {
        val origin = _state.value.serverOrigin
        val sid = sessionId ?: return
        val stok = sessionToken ?: return
        scope.launch {
            val (code, _) = postJson(origin, "/v3/temp/lock", stok, JSONObject().put("session_id", sid))
            if (code == 200) _state.value = _state.value.copy(phase = TempUiPhase.LOCKED)
        }
    }

    fun unlockSession() {
        val origin = _state.value.serverOrigin
        val sid = sessionId ?: return
        val stok = sessionToken ?: return
        if (_state.value.role != TempProtocol.Role.HOST) return
        scope.launch {
            val (code, _) = postJson(origin, "/v3/temp/unlock", stok, JSONObject().put("session_id", sid))
            if (code == 200) _state.value = _state.value.copy(phase = TempUiPhase.CONNECTED)
        }
    }

    fun extendSession(extraMs: Long) {
        val origin = _state.value.serverOrigin
        val sid = sessionId ?: return
        val stok = sessionToken ?: return
        if (_state.value.role != TempProtocol.Role.HOST) return
        scope.launch {
            val body = JSONObject().put("session_id", sid).put("add_ms", extraMs)
            val (code, json) = postJson(origin, "/v3/temp/extend", stok, body)
            if (code == 200) {
                _state.value = _state.value.copy(
                    sessionExpiresAt = json.optLong("expires_at", _state.value.sessionExpiresAt ?: nowMs()),
                    notice = "已延长有效期",
                )
            } else {
                _state.value = _state.value.copy(notice = json.optString("error", "延长失败"))
            }
        }
    }

    fun endSession(reason: String = "local_end") {
        val origin = _state.value.serverOrigin
        val sid = sessionId
        val stok = sessionToken
        failTerminal(TempUiPhase.ENDED, reason, if (reason == "sas_mismatch") "核对码不一致，已取消连接" else "已结束并清空")
        if (sid != null && stok != null) {
            scope.launch {
                runCatching { postJson(origin, "/v3/temp/end", stok, JSONObject().put("session_id", sid)) }
            }
        }
    }

    fun resetToIdle() {
        resetInternal(TempUiPhase.IDLE)
        _state.value = TempUiState(phase = TempUiPhase.IDLE)
    }

    private fun startHostPolling(gen: Int, origin: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (gen == generation.get()) {
                delay(900)
                val pid = pairId ?: break
                val ptok = pairToken ?: break
                val (code, json) = runCatching {
                    getJson(origin, "/v3/temp/status?id=$pid", ptok)
                }.getOrNull() ?: continue
                if (code == 200) {
                    val arr = json.optJSONArray("pending_joins") ?: JSONArray()
                    val joins = buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            add(TempPendingJoin(o.getString("join_id"), o.getString("guest_pk"), o.optString("device_hint", "访客")))
                        }
                    }
                    _state.value = _state.value.copy(pendingJoins = joins)
                } else if (code == 410) {
                    failTerminal(TempUiPhase.EXPIRED, "pair_expired", "连接码已过期")
                    break
                }
            }
        }
    }

    private fun startGuestClaimPolling(gen: Int, origin: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (gen == generation.get()) {
                delay(1000)
                val pid = pairId ?: break
                val ptok = pairToken ?: break
                val kp = myKp ?: break
                val (code, json) = runCatching {
                    getJson(origin, "/v3/temp/status?id=$pid", ptok)
                }.getOrNull() ?: continue
                if (code == 200 && json.optString("state") == "approved") {
                    val (cCode, cJson) = postJson(origin, "/v3/temp/claim", ptok, JSONObject().put("id", pid))
                    if (cCode != 200) continue
                    val hostPk = TempProtocol.parseCanonicalBase64Url32(cJson.getString("host_pk"), "host_pk")
                    val hostTag = TempProtocol.parseCanonicalBase64Url32(cJson.getString("host_confirm"), "host_confirm")
                    val preset = TempProtocol.Preset.fromWire(cJson.optString("preset"))
                    val finalExp = cJson.getLong("expires_at")
                    val th = TempProtocol.computeTranscriptHash(origin, pid, hostPk, kp.publicKey, preset, finalExp)
                    val keys = TempProtocol.deriveKeys(kp.privateKey, hostPk, th)
                    if (!TempProtocol.verifyConfirmTag(keys.kConfirm, TempProtocol.Role.HOST, th, hostTag)) {
                        failTerminal(TempUiPhase.ERROR, "confirm_mismatch", "安全核对失败")
                        break
                    }
                    derived = keys
                    sessionId = cJson.getString("session_id")
                    sessionToken = cJson.getString("guest_token")
                    _state.value = TempUiState(
                        phase = TempUiPhase.CONFIRMING,
                        role = TempProtocol.Role.GUEST,
                        serverOrigin = origin,
                        preset = preset,
                        sessionId = sessionId,
                        sessionExpiresAt = finalExp,
                        confirmDeadline = cJson.optLong("confirm_deadline", nowMs() + 60_000L),
                        sas = keys.sas,
                        peerDevice = cJson.optString("host_device", "房主设备"),
                        canUnlock = false,
                    )
                    connectSessionWs(gen, origin, TempProtocol.Role.GUEST, sessionId!!, sessionToken!!)
                    break
                } else if (code == 410 || code == 404) {
                    failTerminal(TempUiPhase.EXPIRED, "pair_expired", "配对申请已过期或被取消")
                    break
                }
            }
        }
    }

    private fun connectSessionWs(gen: Int, origin: String, role: TempProtocol.Role, sid: String, token: String) {
        ws?.close(1000, "reconnect")
        val wsUrl = origin.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/v3/temp/ws"
        val req = Request.Builder().url(wsUrl).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen != generation.get()) {
                    webSocket.close(1000, "stale")
                    return
                }
                val auth = JSONObject()
                    .put("v", TempProtocol.VERSION)
                    .put("type", "auth")
                    .put("role", role.wire)
                    .put("session_id", sid)
                    .put("token", token)
                webSocket.send(auth.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation.get()) return
                val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
                handleFrame(role, sid, frame)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (gen != generation.get()) return
                val p = _state.value.phase
                if (p == TempUiPhase.CONNECTED || p == TempUiPhase.LOCKED || p == TempUiPhase.CONFIRMING) {
                    _state.value = _state.value.copy(phase = TempUiPhase.FROZEN, frozenUntil = nowMs() + 30_000L)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen != generation.get()) return
                val p = _state.value.phase
                if (p == TempUiPhase.CONNECTED || p == TempUiPhase.LOCKED || p == TempUiPhase.CONFIRMING) {
                    _state.value = _state.value.copy(phase = TempUiPhase.FROZEN, frozenUntil = nowMs() + 30_000L)
                }
            }
        })
    }

    private fun handleFrame(role: TempProtocol.Role, sid: String, frame: JSONObject) {
        val keys = derived ?: return
        when (frame.optString("type")) {
            "authed" -> {
                val st = frame.optString("state")
                val exp = frame.optLong("expires_at", _state.value.sessionExpiresAt ?: 0L)
                if (st == "connected") {
                    serverConnected = true
                    if (userConfirmedSas && peerKcVerified) {
                        _state.value = _state.value.copy(phase = TempUiPhase.CONNECTED, sessionExpiresAt = exp)
                    }
                } else if (st == "pending_confirm" && userConfirmedSas && !sentConfirm) {
                    sendKeyConfirm(keys, role)
                } else if (st == "locked") {
                    _state.value = _state.value.copy(phase = TempUiPhase.LOCKED, sessionExpiresAt = exp)
                }
            }
            "key_confirm" -> {
                val from = frame.optString("from")
                val peerRole = role.peer()
                if (from != peerRole.wire) return
                val tag = runCatching { TempProtocol.parseCanonicalBase64Url32(frame.optString("tag"), "tag") }.getOrNull() ?: run {
                    failTerminal(TempUiPhase.ERROR, "bad_confirm", "收到非规范确认标签")
                    return
                }
                if (!TempProtocol.verifyConfirmTag(keys.kConfirm, peerRole, keys.th, tag)) {
                    failTerminal(TempUiPhase.ERROR, "confirm_mismatch", "安全核对失败")
                    return
                }
                peerKcVerified = true
                if (serverConnected && peerKcVerified && userConfirmedSas && _state.value.phase == TempUiPhase.CONFIRMING) {
                    _state.value = _state.value.copy(phase = TempUiPhase.CONNECTED)
                }
            }
            "state" -> {
                when (frame.optString("state")) {
                    "connected" -> {
                        serverConnected = true
                        if (peerKcVerified && userConfirmedSas) {
                            _state.value = _state.value.copy(phase = TempUiPhase.CONNECTED, frozenUntil = null)
                        }
                    }
                    "locked" -> _state.value = _state.value.copy(phase = TempUiPhase.LOCKED)
                    "frozen" -> _state.value = _state.value.copy(phase = TempUiPhase.FROZEN, frozenUntil = nowMs() + 30_000L)
                    "expired" -> failTerminal(TempUiPhase.EXPIRED, frame.optString("reason", "deadline"), "会话已到期")
                    "ended" -> failTerminal(TempUiPhase.ENDED, frame.optString("reason", "ended"), "会话已结束并清空")
                }
            }
            "msg" -> {
                if (_state.value.phase != TempUiPhase.CONNECTED || !peerKcVerified || !userConfirmedSas) return
                val peerRole = role.peer()
                if (frame.optString("from") != peerRole.wire) return
                val msgId = frame.optString("id")
                val blobObj = frame.optJSONObject("blob") ?: return
                val blob = Blob(blobObj.optString("n"), blobObj.optString("c"))
                val recvKey = if (peerRole == TempProtocol.Role.HOST) keys.kH2G else keys.kG2H
                val payload = TempProtocol.openTempMessage(recvKey, sid, peerRole, msgId, blob)
                if (payload == null) {
                    _state.value = _state.value.copy(notice = "已拒收一条异常或损坏的内容")
                    return
                }
                when (payload) {
                    is TempProtocol.ClipPayload.Text -> appendMessage(
                        TempMessageItem(
                            id = msgId,
                            fromSelf = false,
                            senderLabel = _state.value.peerDevice,
                            timeMs = frame.optLong("ts", nowMs()),
                            status = TempDeliveryStatus.RECEIVED,
                            text = payload.text,
                        )
                    )
                    is TempProtocol.ClipPayload.Image -> {
                        val raw = ClipCrypto.unb64(payload.b64) ?: return
                        appendMessage(
                            TempMessageItem(
                                id = msgId,
                                fromSelf = false,
                                senderLabel = _state.value.peerDevice,
                                timeMs = frame.optLong("ts", nowMs()),
                                status = TempDeliveryStatus.RECEIVED,
                                imageBytes = raw,
                                imageMime = payload.mime,
                                imageWidth = payload.width,
                                imageHeight = payload.height,
                            )
                        )
                    }
                }
                ws?.send(JSONObject().put("v", TempProtocol.VERSION).put("type", "ack").put("id", msgId).toString())
            }
            "ack" -> {
                val id = frame.optString("id")
                if (TempProtocol.isValidLowerHex32(id)) {
                    _state.value = _state.value.copy(
                        messages = _state.value.messages.map {
                            if (it.id == id) it.copy(status = TempDeliveryStatus.DELIVERED) else it
                        }
                    )
                }
            }
            "error" -> {
                val code = frame.optString("code")
                if (code == "ended" || code == "auth_invalid" || code == "replaced") {
                    failTerminal(TempUiPhase.ENDED, code, "会话已结束或服务端已重启")
                }
            }
        }
    }

    private fun appendMessage(item: TempMessageItem) {
        val next = (_state.value.messages + item).toMutableList()
        var evicted = 0
        while (next.size > 20 || next.sumOf { it.byteSize } > 16 * 1024 * 1024) {
            next.removeAt(0)
            evicted++
        }
        val notice = if (evicted > 0) "已移除最早的 $evicted 条记录" else ""
        _state.value = _state.value.copy(messages = next, notice = notice)
    }

    private fun failTerminal(phase: TempUiPhase, code: String, message: String) {
        resetInternal(phase)
        _state.value = TempUiState(phase = phase, errorCode = code, errorMessage = message, endReason = code)
    }

    private fun resetInternal(nextPhase: TempUiPhase) {
        generation.incrementAndGet()
        pollJob?.cancel()
        pollJob = null
        ws?.close(1000, "reset")
        ws = null
        myKp?.wipe()
        myKp = null
        derived?.wipe()
        derived = null
        pairId = null
        pairToken = null
        joinId = null
        sessionId = null
        sessionToken = null
        peerKcVerified = false
        serverConnected = false
        userConfirmedSas = false
        sentConfirm = false
        _state.value = TempUiState(phase = nextPhase)
    }

    private fun postJson(origin: String, path: String, bearer: String?, body: JSONObject): Pair<Int, JSONObject> {
        val rb = body.toString().toRequestBody(jsonMedia)
        val reqBuilder = Request.Builder().url("$origin$path").post(rb)
        if (!bearer.isNullOrBlank()) reqBuilder.header("Authorization", "Bearer $bearer")
        http.newCall(reqBuilder.build()).execute().use { res ->
            res.headers.getDate("Date")?.time?.let { clockOffsetMs = it - System.currentTimeMillis() }
            val text = res.body?.string().orEmpty()
            val json = runCatching { if (text.isBlank()) JSONObject() else JSONObject(text) }.getOrDefault(JSONObject())
            return res.code to json
        }
    }

    private fun getJson(origin: String, path: String, bearer: String?): Pair<Int, JSONObject> {
        val reqBuilder = Request.Builder().url("$origin$path").get()
        if (!bearer.isNullOrBlank()) reqBuilder.header("Authorization", "Bearer $bearer")
        http.newCall(reqBuilder.build()).execute().use { res ->
            res.headers.getDate("Date")?.time?.let { clockOffsetMs = it - System.currentTimeMillis() }
            val text = res.body?.string().orEmpty()
            val json = runCatching { if (text.isBlank()) JSONObject() else JSONObject(text) }.getOrDefault(JSONObject())
            return res.code to json
        }
    }
}
