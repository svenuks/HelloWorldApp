package com.example.socks5vpn.protocol

import java.nio.ByteBuffer

object ChecksumUtils {
    /**
     * Calculates the one's complement checksum of a buffer range.
     */
    fun calculateChecksum(data: ByteArray, offset: Int, length: Int): Short {
        var sum = 0
        var i = offset
        val end = offset + length
        
        while (i < end - 1) {
            val high = (data[i].toInt() and 0xFF) shl 8
            val low = data[i + 1].toInt() and 0xFF
            sum += (high or low)
            i += 2
        }
        
        if (i < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8)
        }
        
        while (sum shr 16 != 0) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        
        return (sum.inv()).toShort()
    }

    /**
     * Calculates the TCP checksum, which includes a pseudo-header.
     */
    fun calculateTcpChecksum(
        packetData: ByteArray,
        ipHeaderOffset: Int,
        tcpHeaderOffset: Int,
        tcpLength: Int
    ): Short {
        // TCP Pseudo-header consists of:
        // Source IP (4 bytes)
        // Destination IP (4 bytes)
        // Reserved (1 byte, 0x00)
        // Protocol (1 byte, 0x06 for TCP)
        // TCP Length (2 bytes, header + data)
        
        var sum = 0
        
        // Add Source IP (bytes 12-15 in IP header)
        val srcIpOffset = ipHeaderOffset + 12
        sum += ((packetData[srcIpOffset].toInt() and 0xFF) shl 8) or (packetData[srcIpOffset + 1].toInt() and 0xFF)
        sum += ((packetData[srcIpOffset + 2].toInt() and 0xFF) shl 8) or (packetData[srcIpOffset + 3].toInt() and 0xFF)
        
        // Add Destination IP (bytes 16-19 in IP header)
        val dstIpOffset = ipHeaderOffset + 16
        sum += ((packetData[dstIpOffset].toInt() and 0xFF) shl 8) or (packetData[dstIpOffset + 1].toInt() and 0xFF)
        sum += ((packetData[dstIpOffset + 2].toInt() and 0xFF) shl 8) or (packetData[dstIpOffset + 3].toInt() and 0xFF)
        
        // Add Protocol (0x06)
        sum += 6
        
        // Add TCP Length
        sum += tcpLength
        
        // Add TCP Header + Data
        var i = tcpHeaderOffset
        val end = tcpHeaderOffset + tcpLength
        
        while (i < end - 1) {
            val high = (packetData[i].toInt() and 0xFF) shl 8
            val low = packetData[i + 1].toInt() and 0xFF
            sum += (high or low)
            i += 2
        }
        
        if (i < end) {
            sum += ((packetData[i].toInt() and 0xFF) shl 8)
        }
        
        while (sum shr 16 != 0) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        
        return (sum.inv()).toShort()
    }
}
