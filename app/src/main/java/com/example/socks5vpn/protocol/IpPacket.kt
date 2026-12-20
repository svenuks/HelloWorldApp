package com.example.socks5vpn.protocol

class IpPacket(val rawBytes: ByteArray) {
    val version: Int
    val ihl: Int // Header length in bytes
    val totalLength: Int
    val protocol: Int
    val sourceIpInt: Int
    val destinationIpInt: Int
    val sourceIp: String get() = intToIpString(sourceIpInt)
    val destinationIp: String get() = intToIpString(destinationIpInt)

    init {
        val firstByte = rawBytes[0].toInt() and 0xFF
        version = firstByte shr 4
        ihl = (firstByte and 0x0F) * 4
        
        totalLength = ((rawBytes[2].toInt() and 0xFF) shl 8) or (rawBytes[3].toInt() and 0xFF)
        protocol = rawBytes[9].toInt() and 0xFF
        
        sourceIpInt = readIpInt(rawBytes, 12)
        destinationIpInt = readIpInt(rawBytes, 16)
    }

    override fun toString(): String {
        return "IPv4 Packet [Proto: $protocol, Src: $sourceIp, Dst: $destinationIp, Len: $totalLength]"
    }

    companion object {
        fun isIPv4(rawBytes: ByteArray, length: Int = rawBytes.size): Boolean {
            if (length < 20) return false
            val version = (rawBytes[0].toInt() and 0xFF) shr 4
            return version == 4
        }

        fun readIpInt(data: ByteArray, offset: Int): Int {
            return ((data[offset].toInt() and 0xFF) shl 24) or
                    ((data[offset + 1].toInt() and 0xFF) shl 16) or
                    ((data[offset + 2].toInt() and 0xFF) shl 8) or
                    (data[offset + 3].toInt() and 0xFF)
        }

        fun intToIpString(value: Int): String {
            return "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"
        }
    }
}
