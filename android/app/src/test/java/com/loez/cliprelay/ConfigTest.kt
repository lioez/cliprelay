package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {
    private val env = """
        # cliprelay
        CLIPRELAY_SERVER=wss://clip.example.com/ws
        CLIPRELAY_TOKEN=test-token-0123456789
        CLIPRELAY_PASSPHRASE="two words"
        CLIPRELAY_DEVICE=phone
        RUST_LOG=cliprelay=debug
    """.trimIndent()

    @Test
    fun parsesDesktopEnvFile() {
        val result = ConfigParser.parse(env)
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        val config = result.config
        assertNotNull(config)
        assertEquals("wss://clip.example.com/ws", config!!.server)
        assertEquals("test-token-0123456789", config.token)
        assertEquals("two words", config.passphrase)
        assertEquals("phone", config.device)
        assertEquals("wss://clip.example.com/ws?device=phone", config.wsUrl())
    }

    @Test
    fun rejectsShortToken() {
        val result = ConfigParser.parse("CLIPRELAY_TOKEN=short")
        assertNull(result.config)
        assertTrue(result.errors.any { it.contains("至少需要 16") })
    }

    @Test
    fun normalizesBareHostAndScheme() {
        assertEquals("wss://example.com/ws", ConfigParser.normalizeServer("example.com"))
        assertEquals("wss://example.com/ws", ConfigParser.normalizeServer("https://example.com/"))
        assertEquals("ws://127.0.0.1:8080/ws", ConfigParser.normalizeServer("http://127.0.0.1:8080"))
    }

    @Test
    fun appendsDeviceOnlyOnce() {
        val config = AppConfig("wss://clip.example.com/ws", "test-token-0123456789", "p", "pixel 7")
        assertEquals("wss://clip.example.com/ws?device=pixel+7", config.wsUrl())
        val pinned = AppConfig("wss://clip.example.com/ws?device=already", "test-token-0123456789", "p", "other")
        assertEquals("wss://clip.example.com/ws?device=already", pinned.wsUrl())
    }

    @Test
    fun importFromClipboardTextKeepsMissingKeys() {
        val base = AppConfig("ws://old/ws", "old-token-0123456789", "old-pass", "old-device")
        val text = "CLIPRELAY_SERVER=wss://new.example/ws\n" +
            "CLIPRELAY_TOKEN=new-token-0123456789\n" +
            "CLIPRELAY_PASSPHRASE=\"two words\"\n"
        val imported = ConfigParser.importFromText(text, base)
        assertEquals("wss://new.example/ws", imported.server)
        assertEquals("new-token-0123456789", imported.token)
        assertEquals("two words", imported.passphrase)
        assertEquals("old-device", imported.device)
    }

    @Test
    fun formatRoundTrips() {
        val config = AppConfig("wss://x/ws", "test-token-0123456789", "pass", "dev")
        val parsed = ConfigParser.parse(ConfigParser.format(config))
        assertEquals(config, parsed.config)
    }
}
