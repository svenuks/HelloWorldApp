package com.example.socks5vpn.protocol

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

object Socks5Client {
    /**
     * Connects to SOCKS5 server and performs greeting and authentication, then requests a CONNECT tunnel.
     * Returns the active connected Socket.
     */
    fun establishTunnel(
        socksHost: String,
        socksPort: Int,
        targetHost: String,
        targetPort: Int,
        username: String = "",
        password: String = "",
        timeoutMs: Int = 10000
    ): Socket {
        val socket = Socket()
        // Protect socket from VPN routing loop
        com.example.socks5vpn.service.Socks5VpnService.instance?.protect(socket)
        try {
            val isLocal = socksHost == "127.0.0.1" || socksHost == "localhost"
            val connectTimeout = if (isLocal) 1500 else 4000
            socket.tcpNoDelay = true
            try {
                socket.sendBufferSize = 128 * 1024
                socket.receiveBufferSize = 128 * 1024
            } catch (_: Exception) {}
            socket.connect(InetSocketAddress(socksHost, socksPort), connectTimeout)
            socket.soTimeout = timeoutMs
            
            val inputStream = socket.getInputStream()
            val outputStream = socket.getOutputStream()
            
            // 1. Handshake / Greeting
            val useAuth = username.isNotEmpty()
            if (useAuth) {
                // Version 5, 2 methods: 0x00 (NO AUTH), 0x02 (USER/PASS)
                outputStream.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            } else {
                // Version 5, 1 method: 0x00 (NO AUTH)
                outputStream.write(byteArrayOf(0x05, 0x01, 0x00))
            }
            outputStream.flush()
            
            val version = inputStream.read()
            val method = inputStream.read()
            
            if (version != 0x05) {
                throw Exception("Invalid SOCKS version: $version")
            }
            
            // 2. Authentication Subnegotiation
            if (method == 0x02) {
                if (!useAuth) {
                    throw Exception("SOCKS5 server requires authentication but none provided")
                }
                
                val userBytes = username.toByteArray(Charsets.UTF_8)
                val passBytes = password.toByteArray(Charsets.UTF_8)
                
                val authPacket = ByteArray(3 + userBytes.size + passBytes.size)
                authPacket[0] = 0x01 // Subnegotiation version
                authPacket[1] = userBytes.size.toByte()
                System.arraycopy(userBytes, 0, authPacket, 2, userBytes.size)
                
                val passOffset = 2 + userBytes.size
                authPacket[passOffset] = passBytes.size.toByte()
                System.arraycopy(passBytes, 0, authPacket, passOffset + 1, passBytes.size)
                
                outputStream.write(authPacket)
                outputStream.flush()
                
                val authVer = inputStream.read()
                val authStatus = inputStream.read()
                
                if (authStatus != 0x00) {
                    throw Exception("SOCKS5 authentication failed with status: $authStatus")
                }
            } else if (method == 0xFF) {
                throw Exception("SOCKS5 server rejected authentication methods")
            } else if (method != 0x00) {
                throw Exception("SOCKS5 server chose unsupported method: $method")
            }
            
            // 3. Connect Request
            // Supports both IPv4 (0x01) and Domain Name (0x03) address types
            val isIpv4 = targetHost.split(".").size == 4 && targetHost.all { it.isDigit() || it == '.' }
            val connectPacket: ByteArray
            
            if (isIpv4) {
                connectPacket = ByteArray(10)
                connectPacket[0] = 0x05
                connectPacket[1] = 0x01 // CONNECT
                connectPacket[2] = 0x00
                connectPacket[3] = 0x01 // IPv4 address type
                
                val ipParts = targetHost.split(".")
                for (i in 0..3) {
                    connectPacket[4 + i] = ipParts[i].toInt().toByte()
                }
                
                connectPacket[8] = ((targetPort shr 8) and 0xFF).toByte()
                connectPacket[9] = (targetPort and 0xFF).toByte()
            } else {
                val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
                connectPacket = ByteArray(7 + hostBytes.size)
                connectPacket[0] = 0x05
                connectPacket[1] = 0x01 // CONNECT
                connectPacket[2] = 0x00
                connectPacket[3] = 0x03 // Domain Name address type
                connectPacket[4] = hostBytes.size.toByte() // Domain Name Length
                System.arraycopy(hostBytes, 0, connectPacket, 5, hostBytes.size)
                
                val portOffset = 5 + hostBytes.size
                connectPacket[portOffset] = ((targetPort shr 8) and 0xFF).toByte()
                connectPacket[portOffset + 1] = (targetPort and 0xFF).toByte()
            }
            
            outputStream.write(connectPacket)
            outputStream.flush()
            
            // Read Connect Response
            val repVer = inputStream.read()
            val repStatus = inputStream.read()
            val repRsv = inputStream.read()
            val repAtyp = inputStream.read()
            
            if (repVer != 0x05) {
                throw Exception("Invalid SOCKS version in connect reply: $repVer")
            }
            if (repStatus != 0x00) {
                throw Exception("SOCKS5 CONNECT failed with status: $repStatus")
            }
            
            // Skip the rest of the address and port (6 bytes for IPv4 address + port)
            val skipCount = when (repAtyp) {
                0x01 -> 6  // IPv4 (4 bytes) + Port (2 bytes)
                0x03 -> {
                    val len = inputStream.read()
                    len + 2 // Domain length + Port (2 bytes)
                }
                0x04 -> 18 // IPv6 (16 bytes) + Port (2 bytes)
                else -> throw Exception("Unsupported address type in response: $repAtyp")
            }
            
            for (i in 0 until skipCount) {
                inputStream.read()
            }
            
            // Now the socket is tunneled successfully!
            socket.soTimeout = 0 // Remove timeout for data transfer
            return socket
            
        } catch (e: Exception) {
            try { socket.close() } catch (ex: Exception) {}
            throw e
        }
    }

    /**
     * Natively resolves a domain name to IPv4 addresses using DNS over SOCKS5 TCP tunnel.
     * Connects to SOCKS5 server, CONNECTs to public DNS server (e.g. 8.8.8.8) on port 53,
     * builds and sends DNS TCP query, parses the DNS response answers.
     */
    fun resolveDomainOverSocks(
        socksHost: String,
        socksPort: Int,
        domain: String,
        dnsServer: String = "8.8.8.8",
        username: String = "",
        password: String = "",
        timeoutMs: Int = 12000
    ): List<String> {
        val socket = establishTunnel(
            socksHost = socksHost,
            socksPort = socksPort,
            targetHost = dnsServer,
            targetPort = 53,
            username = username,
            password = password,
            timeoutMs = timeoutMs
        )
        
        try {
            val output = socket.getOutputStream()
            val input = socket.getInputStream()
            
            // Build DNS query payload for Type A (IPv4)
            val queryBytes = buildDnsQuery(domain)
            val len = queryBytes.size
            
            // Send DNS over TCP: prefixed with 2-byte length
            val request = ByteArray(2 + len)
            request[0] = ((len shr 8) and 0xFF).toByte()
            request[1] = (len and 0xFF).toByte()
            System.arraycopy(queryBytes, 0, request, 2, len)
            
            output.write(request)
            output.flush()
            
            // Read response length (2 bytes)
            val lenBuf = ByteArray(2)
            readFully(input, lenBuf)
            val respLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
            
            // Read full response
            val respBuf = ByteArray(respLen)
            readFully(input, respBuf)
            
            // Parse answers from response buffer
            return parseDnsAnswers(respBuf)
        } finally {
            try { socket.close() } catch (e: Exception) {}
        }
    }

    private fun buildDnsQuery(domain: String): ByteArray {
        val header = byteArrayOf(
            0x12, 0x34, // ID
            0x01, 0x00, // Flags: Standard query
            0x00, 0x01, // Questions: 1
            0x00, 0x00, // Answer RRs: 0
            0x00, 0x00, // Authority RRs: 0
            0x00, 0x00  // Additional RRs: 0
        )
        val nameBytes = java.io.ByteArrayOutputStream()
        val parts = domain.split(".")
        for (part in parts) {
            val partBytes = part.toByteArray(Charsets.UTF_8)
            nameBytes.write(partBytes.size)
            nameBytes.write(partBytes)
        }
        nameBytes.write(0) // End of name
        
        // QTYPE (A = 1) + QCLASS (IN = 1)
        val tail = byteArrayOf(0x00, 0x01, 0x00, 0x01)
        
        return header + nameBytes.toByteArray() + tail
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var bytesRead = 0
        while (bytesRead < buffer.size) {
            val result = input.read(buffer, bytesRead, buffer.size - bytesRead)
            if (result < 0) throw java.io.EOFException("EOF reached before reading fully")
            bytesRead += result
        }
    }

    private fun parseDnsAnswers(respBuf: ByteArray): List<String> {
        val ips = mutableListOf<String>()
        if (respBuf.size < 12) return ips
        
        val answerCount = ((respBuf[6].toInt() and 0xFF) shl 8) or (respBuf[7].toInt() and 0xFF)
        
        var p = 12
        // Skip Question Name
        while (p < respBuf.size) {
            val lenVal = respBuf[p].toInt() and 0xFF
            if (lenVal == 0) {
                p++
                break
            }
            p += lenVal + 1
        }
        p += 4 // Skip QTYPE (2) + QCLASS (2)
        
        // Loop through Answers
        for (i in 0 until answerCount) {
            if (p >= respBuf.size) break
            
            // Skip Name (2 bytes if pointer 0xC0XX, otherwise label sequence)
            if (((respBuf[p].toInt() and 0xFF) and 0xC0) == 0xC0) {
                p += 2
            } else {
                while (p < respBuf.size) {
                    val lenVal = respBuf[p].toInt() and 0xFF
                    if (lenVal == 0) {
                        p++
                        break
                    }
                    p += lenVal + 1
                }
            }
            
            if (p + 10 > respBuf.size) break
            
            val aType = ((respBuf[p].toInt() and 0xFF) shl 8) or (respBuf[p + 1].toInt() and 0xFF)
            val rdLen = ((respBuf[p + 8].toInt() and 0xFF) shl 8) or (respBuf[p + 9].toInt() and 0xFF)
            p += 10
            
            if (p + rdLen > respBuf.size) break
            
            if (aType == 1 && rdLen == 4) { // Type A (IPv4)
                val ip = "${respBuf[p].toInt() and 0xFF}.${respBuf[p + 1].toInt() and 0xFF}.${respBuf[p + 2].toInt() and 0xFF}.${respBuf[p + 3].toInt() and 0xFF}"
                ips.add(ip)
            }
            p += rdLen
        }
        
        return ips
    }
}
