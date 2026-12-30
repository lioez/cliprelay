package com.loez.cliprelay

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PluginTest {
    private val bytes get() = File("src/main/assets/plugins/network.crp").readBytes()
    @Test fun signedCatalogAndCadence() {
        val p = Plugin.verify(bytes)
        assertEquals("network",p.id)
        assertEquals(5,p.interval(true,false))
        assertEquals(60,p.interval(false,false))
        assertEquals(120,p.interval(true,true))
        assertTrue(p.accepts("tcp",443))
        assertFalse(p.copy(ports=setOf(80)).accepts("tcp",443))
    }
    @Test fun rejectsChangesAndOversize() {
        for (bad in listOf(bytes + 32, ByteArray(8193), byteArrayOf(), bytes.copyOf(91))) {
            assertTrue(runCatching { Plugin.verify(bad) }.isFailure)
        }
    }
}
