package com.loez.cliprelay

import android.content.Context
import android.os.Build
import java.net.URLEncoder

private const val DEFAULT_SERVER = ""

data class AppConfig(
    val server: String = DEFAULT_SERVER,
    val token: String = "",
    val passphrase: String = "",
    val device: String = ""
) {
    /** wss URL with the device name as a query parameter. */
    fun wsUrl(): String {
        val base = ConfigParser.normalizeServer(server)
        if (base.contains("device=")) return base
        val separator = if (base.contains('?')) '&' else '?'
        return base + separator + "device=" + URLEncoder.encode(device, "UTF-8")
    }

    fun ready(): Boolean = ConfigParser.validate(this).isEmpty()
}

data class ParseResult(val config: AppConfig?, val errors: List<String>)

/**
 * Parses the same KEY=VALUE file the desktop agent uses. Quoted values are
 * accepted, unknown keys are ignored so a copied ~/.config/cliprelay/env works.
 */
object ConfigParser {
    const val KEY_SERVER = "CLIPRELAY_SERVER"
    const val KEY_TOKEN = "CLIPRELAY_TOKEN"
    const val KEY_PASSPHRASE = "CLIPRELAY_PASSPHRASE"
    const val KEY_DEVICE = "CLIPRELAY_DEVICE"

    fun parse(text: String, base: AppConfig = AppConfig()): ParseResult {
        var server = base.server
        var token = base.token
        var passphrase = base.passphrase
        var device = base.device

        val errors = mutableListOf<String>()
        var lineNo = 0
        for (raw in text.lineSequence()) {
            lineNo++
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) {
                errors.add("第 " + lineNo + " 行缺少 KEY=VALUE 的等号")
                continue
            }
            val key = line.substring(0, eq).trim()
            val value = unquote(line.substring(eq + 1).trim())
            when (key) {
                KEY_SERVER -> server = value
                KEY_TOKEN -> token = value
                KEY_PASSPHRASE -> passphrase = value
                KEY_DEVICE -> device = value
                else -> Unit
            }
        }
        if (errors.isNotEmpty()) return ParseResult(null, errors)

        val config = AppConfig(
            server = normalizeServer(server),
            token = token.trim(),
            passphrase = passphrase,
            device = device.trim()
        )
        val validation = validate(config)
        return if (validation.isEmpty()) ParseResult(config, emptyList()) else ParseResult(null, validation)
    }

    /** Import CLIPRELAY_* lines from arbitrary clipboard text, keeping base values for missing keys. */
    fun importFromText(text: String, base: AppConfig): AppConfig {
        var server = base.server
        var token = base.token
        var passphrase = base.passphrase
        var device = base.device
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = unquote(line.substring(eq + 1).trim())
            when (key) {
                KEY_SERVER -> server = value
                KEY_TOKEN -> token = value
                KEY_PASSPHRASE -> passphrase = value
                KEY_DEVICE -> device = value
            }
        }
        return AppConfig(
            server = normalizeServer(server),
            token = token.trim(),
            passphrase = passphrase,
            device = device.trim()
        )
    }

    fun validate(config: AppConfig): List<String> {
        val errors = mutableListOf<String>()
        if (config.server.isBlank()) {
            errors.add("请输入服务器地址")
        } else if (!config.server.startsWith("ws://") && !config.server.startsWith("wss://")) {
            errors.add("服务器地址须以 ws:// 或 wss:// 开头")
        }
        if (config.managedRoomId != null && runCatching { ManagedRooms.endpoint(config) }.isFailure) {
            errors.add("房间须使用安全的服务器地址")
        }
        if (config.token.isBlank()) {
            errors.add("请输入房间令牌")
        } else if (config.token.length < 16) {
            errors.add("房间令牌至少需要 16 个字符")
        }
        if (config.passphrase.isBlank()) {
            errors.add("请输入加密口令")
        }
        if (config.device.isBlank()) {
            errors.add("请输入设备名称")
        }
        return errors
    }

    fun normalizeServer(raw: String): String {
        var server = raw.trim()
        if (server.isEmpty()) return server
        server = when {
            server.startsWith("wss://") || server.startsWith("ws://") -> server
            server.startsWith("https://") -> "wss://" + server.removePrefix("https://")
            server.startsWith("http://") -> "ws://" + server.removePrefix("http://")
            else -> "wss://" + server
        }
        while (server.endsWith("/")) server = server.dropLast(1)
        val afterScheme = server.substringAfter("://")
        if (!afterScheme.contains('/')) server = server + "/ws"
        return server
    }

    fun format(config: AppConfig): String {
        return KEY_SERVER + "=" + config.server + "\n" +
            KEY_TOKEN + "=" + config.token + "\n" +
            KEY_PASSPHRASE + "=" + config.passphrase + "\n" +
            KEY_DEVICE + "=" + config.device + "\n"
    }

    private fun unquote(value: String): String {
        if (value.length >= 2) {
            val first = value.first()
            val last = value.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length - 1)
            }
        }
        return value
    }
}

class ConfigStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("cliprelay", Context.MODE_PRIVATE)

    fun load(): AppConfig {
        val device = prefs.getString("device", null)?.takeIf { it.isNotBlank() } ?: defaultDevice()
        return AppConfig(
            server = prefs.getString("server", null) ?: DEFAULT_SERVER,
            token = prefs.getString("token", null) ?: "",
            passphrase = prefs.getString("passphrase", null) ?: "",
            device = device
        )
    }

    fun save(config: AppConfig) {
        prefs.edit()
            .putString("server", config.server)
            .putString("token", config.token)
            .putString("passphrase", config.passphrase)
            .putString("device", config.device)
            .apply()
    }

    // Use Android's actual share target state as the only source of truth.
    private val transferTarget = android.content.ComponentName(appContext, TransferActivity::class.java)
    var transfersEnabled: Boolean
        get() = appContext.packageManager.getComponentEnabledSetting(transferTarget) ==
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        set(value) {
            appContext.packageManager.setComponentEnabledSetting(
                transferTarget,
                if (value) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                android.content.pm.PackageManager.DONT_KILL_APP
            )
            if (!value) appContext.getSystemService(android.app.NotificationManager::class.java).cancel(102)
        }

    var hideInRecents: Boolean
        get() = prefs.getBoolean("hideInRecents", false)
        set(value) { prefs.edit().putBoolean("hideInRecents", value).apply() }

    var wasBound: Boolean
        get() = prefs.getBoolean("wasBound", false)
        set(value) { prefs.edit().putBoolean("wasBound", value).apply() }

    var guardEnabled: Boolean
        get() = prefs.getBoolean("guardEnabled", false)
        set(value) { prefs.edit().putBoolean("guardEnabled", value).apply() }

    var lastEnabled: Boolean
        get() = prefs.getBoolean("lastEnabled", false) && (bootEnabled() ||
            UsbProtocol.isSameBoot(prefs.getInt("enabledBoot", -1), currentBootCount()))
        set(value) {
            prefs.edit().putBoolean("lastEnabled", value).putInt("enabledBoot", currentBootCount()).apply()
        }

    var paused: Boolean
        get() = prefs.getBoolean(KEY_PAUSED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PAUSED, value).apply()
        }

    fun currentBootCount(): Int = try {
        android.provider.Settings.Global.getInt(appContext.contentResolver, "boot_count", -2)
    } catch (_: Throwable) {
        -2
    }

    /**
     * Persistent notification / foreground service. Default: off when an
     * accessibility service is already enabled (GKD-style binding), else on.
     */
    fun hasExplicitNotifyPref(): Boolean = prefs.contains(KEY_NOTIFY)

    fun notifyEnabled(): Boolean {
        if (prefs.contains(KEY_NOTIFY)) return prefs.getBoolean(KEY_NOTIFY, true)
        return !Permissions.hasAccessibilityService(appContext)
    }

    fun setNotifyEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFY, enabled).apply()
    }

    /** Continuous background focus-polling; default on. */
    fun backgroundPollEnabled(): Boolean {
        return prefs.getBoolean(KEY_BG_POLL, false)
    }

    fun setBackgroundPollEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BG_POLL, enabled).apply()
    }

    fun imagesEnabled(): Boolean = prefs.getBoolean(KEY_IMAGES, true)

    fun setImagesEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_IMAGES, enabled).apply()
    }

    /** Unified switch shared by ordinary, Shizuku, and USB channels. Defaults to true. */
    fun skipSensitiveEnabled(): Boolean = prefs.getBoolean(KEY_SKIP_SENSITIVE, true)

    fun setSkipSensitiveEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SKIP_SENSITIVE, enabled).apply()
    }

    fun maxPayloadBytes(): Int = prefs.getInt(KEY_MAX_BYTES, 2 * 1024 * 1024).coerceIn(1, 2 * 1024 * 1024)

    fun setMaxPayloadBytes(bytes: Int) {
        prefs.edit().putInt(KEY_MAX_BYTES, bytes).apply()
    }

    fun bootEnabled(): Boolean = prefs.getBoolean(KEY_BOOT, true)

    fun setBootEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BOOT, enabled).apply()
    }

    var ignoredUpdateVersion: String
        get() = prefs.getString(KEY_IGNORED_UPDATE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_IGNORED_UPDATE, value.trim()).apply()
        }

    var themeMode: ThemeMode
        get() = ThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, null))
        set(value) {
            prefs.edit().putString(KEY_THEME_MODE, value.key).apply()
            ThemeState.updateMode(value)
        }

    var dynamicColorEnabled: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC_COLOR, true)
        set(value) {
            prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, value).apply()
            ThemeState.updateDynamicColor(value)
        }

    var appPalette: AppPalette
        get() = AppPalette.fromKey(prefs.getString(KEY_APP_PALETTE, null))
        set(value) {
            prefs.edit().putString(KEY_APP_PALETTE, value.key).apply()
            ThemeState.updatePalette(value)
        }

    companion object {
        private const val KEY_NOTIFY = "notifyEnabled"
        private const val KEY_BG_POLL = "bgPollEnabled"
        private const val KEY_IMAGES = "imagesEnabled"
        private const val KEY_SKIP_SENSITIVE = "skipSensitive"
        private const val KEY_PAUSED = "paused"
        private const val KEY_MAX_BYTES = "maxPayloadBytes"
        private const val KEY_BOOT = "bootEnabled"
        private const val KEY_IGNORED_UPDATE = "ignoredUpdateVersion"
        private const val KEY_THEME_MODE = "themeMode"
        private const val KEY_DYNAMIC_COLOR = "dynamicColor"
        private const val KEY_APP_PALETTE = "appPalette"

        fun defaultDevice(): String {
            val model = Build.MODEL ?: ""
            val cleaned = model.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
            return if (cleaned.isEmpty()) "android" else "android-" + cleaned
        }
    }
}
