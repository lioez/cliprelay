package com.loez.cliprelay

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PluginLogTest {
    @Test fun boundedNewestFirst() {
        var log = ""
        repeat(220) { log=PluginLog.append(log,"event $it") }
        assertEquals(200,log.lines().size)
        assertEquals("event 219",log.lines().first())
        assertEquals("event 20",log.lines().last())
    }
    @Test fun omitRawExceptionMessages() {
        val result = PluginLog.explain(IOException("private-value 192.0.2.1"),"写入记录")
        assertTrue(result.contains("存储"))
        assertFalse(result.contains("private-value"))
        assertFalse(result.contains("192.0.2.1"))
    }
}
