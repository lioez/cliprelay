package com.loez.cliprelay

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class FaultJournalTest {
    @Test fun displayUsesRoomNameAndLocalGuidance() {
        val catalog = JSONObject(java.io.File("../../crates/diagnostics/assets/faults-zh.json").readText())
        val event = JSONObject("""{"device":"Office","source":"desktop","fault":"relay_connect_failed","advice":"fake"}""")
        val result = FaultJournal.describe(event, catalog, null)
        assertEquals("Office · 电脑", result.getString("device_label"))
        assertTrue(result.getString("advice").contains("重连"))
        assertEquals("房间身份验证失败", FaultJournal.describe(event.put("http_status",401),catalog,null).getString("summary"))
        val old = JSONObject("""{"source":"android","fault":"future_code"}""")
        assertEquals("Android", FaultJournal.describe(old, catalog, null).getString("device_label"))
        assertEquals("未识别的故障", old.getString("summary"))
    }

    @Test fun replayOnlyToOriginalRelayAndCredential() {
        val config = AppConfig(server = "wss://one.example/ws", token = "test-token")
        val tag = checkNotNull(FaultJournal.routingTag(config))
        val legacy = """{"fault":"relay_closed"}"""
        val line = JSONObject(legacy).put("_route", tag).toString()
        assertEquals(legacy, FaultJournal.visibleLine(line, tag))
        assertEquals(legacy, FaultJournal.visibleLine(line, null))
        assertNull(FaultJournal.visibleLine(legacy, tag))
        assertNull(FaultJournal.visibleLine(line, checkNotNull(FaultJournal.routingTag(config.copy(token = "new")))))
        assertNull(FaultJournal.visibleLine(line, checkNotNull(FaultJournal.routingTag(config.copy(server = "wss://two.example/ws")))))
        assertNull(FaultJournal.routingTag(config.copy(token = "")))
        assertNull(FaultJournal.visibleLine("truncated", tag))
    }
}
