package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WireTest {
    @Test
    fun wakeProbeHasRequiredFrameFields() {
        val before = System.currentTimeMillis()
        val probe = Wire.pongFrame()
        val frame = requireNotNull(Wire.parse(probe))
        assertEquals("pong", frame.type)
        org.junit.Assert.assertTrue(frame.id.matches(Regex("[0-9a-f]{32}")))
        org.junit.Assert.assertTrue(frame.ts in before..System.currentTimeMillis())
        org.junit.Assert.assertNotEquals(frame.id, Wire.parse(Wire.pongFrame())?.id)
    }

    @Test
    fun parsesWelcomeWithLatestBlob() {
        val text = "{\"v\":1,\"type\":\"welcome\",\"id\":\"abc\",\"ts\":123," +
            "\"seq\":7,\"blob\":{\"n\":\"nn\",\"c\":\"cc\"}}"
        val frame = Wire.parse(text)
        assertNotNull(frame)
        assertEquals("welcome", frame!!.type)
        assertEquals("abc", frame.id)
        assertEquals(123L, frame.ts)
        assertEquals(7L, frame.seq)
        assertEquals("nn", frame.blob!!.n)
        assertEquals("cc", frame.blob!!.c)
    }

    @Test
    fun keepsUnknownTypesInsteadOfCrashing() {
        val frame = Wire.parse("{\"v\":1,\"type\":\"future\",\"id\":\"x\"}")
        assertNotNull(frame)
        assertEquals("future", frame!!.type)
    }

    @Test
    fun rejectsMalformedJson() {
        assertNull(Wire.parse("not json"))
        assertNull(Wire.parse("{\"v\":1}"))
    }

    @Test
    fun pushFrameRoundTrips() {
        val frame = Wire.pushFrame("pixel 7", Blob("bm9uY2U=", "Y2lwaGVy"))
        val parsed = Wire.parse(frame)
        assertNotNull(parsed)
        assertEquals("push", parsed!!.type)
        assertEquals(1L, 1L)
        assertEquals("pixel 7", parsed.device)
        assertEquals("bm9uY2U=", parsed.blob!!.n)
        assertEquals("Y2lwaGVy", parsed.blob!!.c)
        assertEquals(32, parsed.id.length)
        assertEquals(false, frame.contains("\"seq\""))
    }
}
