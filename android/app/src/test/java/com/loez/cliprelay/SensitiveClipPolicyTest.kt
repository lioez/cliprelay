package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveClipPolicyTest {
    @Test
    fun skipsSensitiveWhenEnabled() {
        assertTrue(SensitiveClipPolicy.shouldSkip(skipSensitiveEnabled = true, markedSensitive = true))
        assertFalse(SensitiveClipPolicy.shouldSkip(skipSensitiveEnabled = true, markedSensitive = false))
    }

    @Test
    fun allowsSensitiveWhenDisabled() {
        assertFalse(SensitiveClipPolicy.shouldSkip(skipSensitiveEnabled = false, markedSensitive = true))
        assertFalse(SensitiveClipPolicy.shouldSkip(skipSensitiveEnabled = false, markedSensitive = false))
    }

    @Test
    fun usbProtocolEncodesReplyFlags() {
        assertEquals(UsbProtocol.FLAG_DENY, UsbProtocol.replyFlag(allowed = false, skipSensitive = true))
        assertEquals(UsbProtocol.FLAG_DENY, UsbProtocol.replyFlag(allowed = false, skipSensitive = false))
        assertEquals(UsbProtocol.FLAG_ALLOW_SKIP_SENSITIVE, UsbProtocol.replyFlag(allowed = true, skipSensitive = true))
        assertEquals(UsbProtocol.FLAG_ALLOW_INCLUDE_SENSITIVE, UsbProtocol.replyFlag(allowed = true, skipSensitive = false))
    }

    @Test
    fun usbProtocolChecksSameBoot() {
        assertTrue(UsbProtocol.isSameBoot(42, 42))
        assertFalse(UsbProtocol.isSameBoot(42, 43))
        assertFalse(UsbProtocol.isSameBoot(-2, -2))
        assertFalse(UsbProtocol.isSameBoot(-1, 1))
    }

    @Test
    fun shizukuBackoffStopsAfterThreeAttempts() {
        assertEquals(1_000L, EnhancementBackoff.delayForAttempt(0))
        assertEquals(3_000L, EnhancementBackoff.delayForAttempt(1))
        assertEquals(10_000L, EnhancementBackoff.delayForAttempt(2))
        assertNull(EnhancementBackoff.delayForAttempt(3))
        assertNull(EnhancementBackoff.delayForAttempt(-1))
    }
}
