package com.loez.cliprelay

import org.junit.Assert.*
import org.junit.Test

class NetSampleTest {
    @Test fun procAddresses() {
        fun parse(ip: String) = NetSample.parse("10344 tcp $ip:01BB 02 00000003 189 0")
        assertEquals("1.2.3.4",parse("04030201")?.ip)
        assertEquals(443,parse("04030201")?.port)
        assertEquals("1.2.3.4",parse("0000000000000000FFFF000004030201")?.ip)
        assertNull(parse("0100007F"))
        assertEquals("2001:db8:0:0:0:0:0:1",parse("B80D0120000000000000000001000000")?.ip)
    }
}
