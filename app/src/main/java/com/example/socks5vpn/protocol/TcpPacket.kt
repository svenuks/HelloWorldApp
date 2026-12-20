package com.example.socks5vpn.protocol

import java.util.concurrent.atomic.AtomicInteger

class TcpPacket(val ipPacket: IpPacket) {
    val sourcePort: Int
    val destinationPort: Int
    val sequenceNumber: Long
    val acknowledgmentNumber: Long
    val dataOffset: Int // Header length in bytes
    val flags: Int
    val windowSize: Int
    val payloadOffset: Int
    val payloadLength: Int

    val isSYN: Boolean get() = (flags and FLAG_SYN) != 0
    val isACK: Boolean get() = (flags and FLAG_ACK) != 0
    val isFIN: Boolean get() = (flags and FLAG_FIN) != 0
    val isRST: Boolean get() = (flags and FLAG_RST) != 0
    val isPSH: Boolean get() = (flags and FLAG_PSH) != 0

    init {
        val raw = ipPacket.rawBytes
        val tcpOffset = ipPacket.ihl
        
        sourcePort = ((raw[tcpOffset].toInt() and 0xFF) shl 8) or (raw[tcpOffset + 1].toInt() and 0xFF)
        destinationPort = ((raw[tcpOffset + 2].toInt() and 0xFF) shl 8) or (raw[tcpOffset + 3].toInt() and 0xFF)
        
        sequenceNumber = readUint32(raw, tcpOffset + 4)
        acknowledgmentNumber = readUint32(raw, tcpOffset + 8)
        
        val offsetByte = raw[tcpOffset + 12].toInt() and 0xFF
        dataOffset = (offsetByte shr 4) * 4
        
        flags = raw[tcpOffset + 13].toInt() and 0xFF
        windowSize = ((raw[tcpOffset + 14].toInt() and 0xFF) shl 8) or (raw[tcpOffset + 15].toInt() and 0xFF)
        
        payloadOffset = tcpOffset + dataOffset
        payloadLength = ipPacket.totalLength - ipPacket.ihl - dataOffset
    }

    fun getPayload(): ByteArray {
        if (payloadLength <= 0) return ByteArray(0)
        val payload = ByteArray(payloadLength)
        System.arraycopy(ipPacket.rawBytes, payloadOffset, payload, 0, payloadLength)
        return payload
    }

    private fun readUint32(data: ByteArray, offset: Int): Long {
        return (((data[offset].toLong() and 0xFF) shl 24) or
                ((data[offset + 1].toLong() and 0xFF) shl 16) or
                ((data[offset + 2].toLong() and 0xFF) shl 8) or
                (data[offset + 3].toLong() and 0xFF))
    }

    override fun toString(): String {
        return "TCP Packet [SrcPort: $sourcePort, DstPort: $destinationPort, Seq: $sequenceNumber, Ack: $acknowledgmentNumber, Flags: ${getFlagsString()}, PayloadLen: $payloadLength]"
    }

    private fun getFlagsString(): String {
        val sb = StringBuilder()
        if (isSYN) sb.append("SYN ")
        if (isACK) sb.append("ACK ")
        if (isFIN) sb.append("FIN ")
        if (isRST) sb.append("RST ")
        if (isPSH) sb.append("PSH ")
        return sb.toString().trim()
    }

    companion object {
        const val FLAG_FIN = 0x01
        const val FLAG_SYN = 0x02
        const val FLAG_RST = 0x04
        const val FLAG_PSH = 0x08
        const val FLAG_ACK = 0x10

        private val ipIdCounter = AtomicInteger(0)

        private fun nextIpId(): Int {
            return ipIdCounter.incrementAndGet() and 0xFFFF
        }

        /**
         * Builds a complete raw IP/TCP packet from the scratch.
         */
        fun buildPacket(
            srcIp: Int,
            dstIp: Int,
            srcPort: Int,
            dstPort: Int,
            seqNumber: Long,
            ackNumber: Long,
            flags: Int,
            windowSize: Int = 65535,
            payload: ByteArray? = null,
            payloadOffset: Int = 0,
            payloadLength: Int = payload?.size ?: 0,
            mss: Int? = null
        ): ByteArray {
            val payloadSize = payloadLength
            val ipHeaderLen = 20
            val tcpHeaderLen = if (mss != null) 24 else 20
            val totalPacketLen = ipHeaderLen + tcpHeaderLen + payloadSize
            
            val packet = ByteArray(totalPacketLen)
            
            // --- BUILD IP HEADER ---
            packet[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
            packet[1] = 0x00.toByte() // DSCP/ECN
            
            // Total Length (2 bytes)
            packet[2] = ((totalPacketLen shr 8) and 0xFF).toByte()
            packet[3] = (totalPacketLen and 0xFF).toByte()
            
            // Identification (2 bytes)
            val ipId = nextIpId()
            packet[4] = ((ipId shr 8) and 0xFF).toByte()
            packet[5] = (ipId and 0xFF).toByte()
            
            // Flags/Fragment Offset (2 bytes, set DF - Don't Fragment)
            packet[6] = 0x40.toByte()
            packet[7] = 0x00.toByte()
            
            packet[8] = 64.toByte() // TTL (Time To Live)
            packet[9] = 6.toByte()  // Protocol: TCP (6)
            
            // Source & Destination IP addresses
            writeIpIntToBytes(srcIp, packet, 12)
            writeIpIntToBytes(dstIp, packet, 16)
            
            // Calculate IP Checksum (will do after filling IP header)
            val ipChecksum = ChecksumUtils.calculateChecksum(packet, 0, ipHeaderLen)
            packet[10] = ((ipChecksum.toInt() shr 8) and 0xFF).toByte()
            packet[11] = (ipChecksum.toInt() and 0xFF).toByte()
            
            // --- BUILD TCP HEADER ---
            val tcpOffset = ipHeaderLen
            
            // Source & Destination Ports
            packet[tcpOffset] = ((srcPort shr 8) and 0xFF).toByte()
            packet[tcpOffset + 1] = (srcPort and 0xFF).toByte()
            packet[tcpOffset + 2] = ((dstPort shr 8) and 0xFF).toByte()
            packet[tcpOffset + 3] = (dstPort and 0xFF).toByte()
            
            // Sequence Number (4 bytes)
            writeUint32(seqNumber, packet, tcpOffset + 4)
            
            // Acknowledgment Number (4 bytes)
            writeUint32(ackNumber, packet, tcpOffset + 8)
            
            // Data Offset (5 = 20 bytes, 6 = 24 bytes with 4-byte MSS option)
            packet[tcpOffset + 12] = (if (mss != null) 0x60 else 0x50).toByte()
            
            // Flags
            packet[tcpOffset + 13] = (flags and 0xFF).toByte()
            
            // Window Size (2 bytes)
            packet[tcpOffset + 14] = ((windowSize shr 8) and 0xFF).toByte()
            packet[tcpOffset + 15] = (windowSize and 0xFF).toByte()
            
            // Urgent Pointer & Checksum defaults to 0
            packet[tcpOffset + 18] = 0x00.toByte()
            packet[tcpOffset + 19] = 0x00.toByte()

            if (mss != null) {
                packet[tcpOffset + 20] = 0x02.toByte() // Kind: MSS
                packet[tcpOffset + 21] = 0x04.toByte() // Length: 4
                packet[tcpOffset + 22] = ((mss shr 8) and 0xFF).toByte()
                packet[tcpOffset + 23] = (mss and 0xFF).toByte()
            }
            
            // --- WRITE PAYLOAD ---
            if (payload != null && payloadSize > 0) {
                System.arraycopy(payload, payloadOffset, packet, ipHeaderLen + tcpHeaderLen, payloadSize)
            }
            
            // --- CALCULATE TCP CHECKSUM ---
            val tcpLen = tcpHeaderLen + payloadSize
            val tcpChecksum = ChecksumUtils.calculateTcpChecksum(packet, 0, tcpOffset, tcpLen)
            packet[tcpOffset + 16] = ((tcpChecksum.toInt() shr 8) and 0xFF).toByte()
            packet[tcpOffset + 17] = (tcpChecksum.toInt() and 0xFF).toByte()
            
            return packet
        }

        private fun writeIpIntToBytes(ip: Int, dest: ByteArray, offset: Int) {
            dest[offset] = ((ip ushr 24) and 0xFF).toByte()
            dest[offset + 1] = ((ip ushr 16) and 0xFF).toByte()
            dest[offset + 2] = ((ip ushr 8) and 0xFF).toByte()
            dest[offset + 3] = (ip and 0xFF).toByte()
        }

        private fun writeUint32(value: Long, dest: ByteArray, offset: Int) {
            dest[offset] = ((value shr 24) and 0xFF).toByte()
            dest[offset + 1] = ((value shr 16) and 0xFF).toByte()
            dest[offset + 2] = ((value shr 8) and 0xFF).toByte()
            dest[offset + 3] = (value and 0xFF).toByte()
        }
    }
}
