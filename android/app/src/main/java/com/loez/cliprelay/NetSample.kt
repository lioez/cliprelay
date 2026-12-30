package com.loez.cliprelay

import java.net.InetAddress

internal data class NetSample(val uid: Int, val protocol: String, val ip: String, val port: Int,
    val state: String, val retries: Int, val socket: String, val tunnel: Boolean) {
    companion object {
        fun parse(line: String): NetSample? {
            val f = line.split(' ')
            require(f.size == 7 && f[1] in setOf("tcp","udp"))
            val address = f[2].substringBefore(':')
            require(address.length == 8 || address.length == 32)
            val bytes = ByteArray(address.length/2) { i ->
                val offset = (i xor 3)*2
                address.substring(offset,offset+2).toInt(16).toByte()
            }
            val ip = InetAddress.getByAddress(bytes)
            if (ip.isLoopbackAddress || ip.isAnyLocalAddress) return null
            val port = f[2].substringAfter(':').toInt(16)
            return NetSample(f[0].toInt(),f[1],ip.hostAddress!!,port,f[3],f[4].toInt(16),f[5],f[6]=="1")
        }
    }
}
