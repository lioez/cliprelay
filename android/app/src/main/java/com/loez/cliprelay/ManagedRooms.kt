package com.loez.cliprelay

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

internal object ManagedRooms {
    private const val PREFIX = "cliprelay://join#"
    private val hex32 = Regex("[0-9a-f]{32}")
    private val hex64 = Regex("[0-9a-f]{64}")
    private val client = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false).build()
    private val format = "application/json".toMediaType()

    class Rejected(val status: Int) : Exception()

    data class Invitation(val server: String, val room: String, val code: String, val key: String)

    fun origin(value: String): String {
        val url = value.trim().toHttpUrlOrNull() ?: error("invalid origin")
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null && url.encodedPath == "/")
        return url.toString().removeSuffix("/")
    }

    fun decode(value: String): Invitation {
        require(value.length <= 4096 && value.startsWith(PREFIX))
        val json = JSONObject(Base64.decode(value.removePrefix(PREFIX), Base64.URL_SAFE).decodeToString())
        require(json.getInt("v") == 2)
        return Invitation(origin(json.getString("server")), json.getString("room"),
            json.getString("code"), json.getString("key")).also {
            require(hex32.matches(it.room) && hex64.matches(it.code) && hex64.matches(it.key))
        }
    }

    fun encode(invite: Invitation): String {
        val value = JSONObject().put("v", 2).put("server", invite.server)
            .put("room", invite.room).put("code", invite.code).put("key", invite.key)
        return PREFIX + Base64.encodeToString(value.toString().encodeToByteArray(),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    fun randomHex(bytes: Int): String = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Synchronized
    fun installationSecret(context: Context): String {
        val store = context.getSharedPreferences("managed_rooms", Context.MODE_PRIVATE)
        return store.getString("installation_secret", null) ?: randomHex(32).also {
            check(store.edit().putString("installation_secret", it).commit())
        }
    }

    fun registration(seed: String, invite: Invitation): Pair<String, String> {
        fun digest(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        val scope = "$seed:${invite.server}:${invite.room}"
        return digest("id:$scope").take(32) to digest("credential:$scope:${invite.code}")
    }

    fun token(room: String, member: String, secret: String) = "m2.$room.$member.$secret"

    fun config(server: String, room: String, member: String, secret: String, key: String, device: String) =
        AppConfig("wss://" + server.removePrefix("https://") + "/v2/ws", token(room, member, secret), key, device)

    fun endpoint(config: AppConfig) = origin("https://" + config.server.removePrefix("wss://").removeSuffix("/v2/ws"))

    suspend fun request(server: String, op: String, token: String? = null, fields: JSONObject = JSONObject()): JSONObject =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(origin(server) + "/v2/rooms")
                .post(fields.put("op", op).toString().toRequestBody(format))
            if (token != null) request.header("Authorization", "Bearer $token")
            client.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) throw Rejected(response.code)
                JSONObject(checkNotNull(response.body).string())
            }
        }
}

internal val AppConfig.managedRoomId: String?
    get() = token.split('.').takeIf { it.size == 4 && it[0] == "m2" }?.get(1)
