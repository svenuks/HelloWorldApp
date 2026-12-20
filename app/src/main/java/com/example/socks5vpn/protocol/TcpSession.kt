package com.example.socks5vpn.protocol

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

enum class TcpState {
    LISTEN,
    SYN_RECEIVED,
    ESTABLISHED,
    CLOSE_WAIT,
    LAST_ACK,
    CLOSED
}

class TcpSession(
    val key: String,
    val clientIp: Int,
    val clientPort: Int,
    val remoteIp: Int,
    val remotePort: Int,
    private val socksHost: String,
    private val socksPort: Int,
    private val socksUser: String,
    private val socksPass: String,
    private val scope: CoroutineScope,
    private val tunWriter: (ByteArray) -> Unit,
    private val onClose: () -> Unit
) {
    var state = TcpState.LISTEN
        private set

    private var clientSeq = 0L // Next sequence number expected from client
    private var clientAck = 0L // Acknowledgment number sent to client
    
    private var serverSeq = 0L // Next sequence number sent to client
    private var serverAck = 0L // Acknowledgment number expected from client

    private var socksSocket: Socket? = null
    private var socksOutput: OutputStream? = null
    private var socksInput: InputStream? = null
    private var readingJob: Job? = null
    private var writingJob: Job? = null
    private val remoteHost = IpPacket.intToIpString(remoteIp)
    
    @Volatile var lastActiveMs = System.currentTimeMillis()
    private val writeChannel = Channel<ByteArray>(256)

    companion object {
        private const val TAG = "TcpSession"
    }

    /**
     * Handles an incoming packet from the client (via TUN)
     */
    @Synchronized
    fun handlePacket(packet: TcpPacket) {
        // Log.d(TAG, "[$key] [State: $state] Packet Recv: $packet")
        lastActiveMs = System.currentTimeMillis()
        
        if (packet.isRST) {
            close()
            return
        }

        when (state) {
            TcpState.LISTEN -> {
                if (packet.isSYN) {
                    // 1. Receive SYN
                    clientSeq = packet.sequenceNumber
                    serverSeq = (Math.random() * 1000000).toLong() + 10000
                    
                    serverAck = clientSeq + 1
                    clientAck = serverSeq + 1
                    
                    state = TcpState.SYN_RECEIVED
                    
                    // 2. Send SYN-ACK
                    val synAckPacket = TcpPacket.buildPacket(
                        srcIp = remoteIp,
                        dstIp = clientIp,
                        srcPort = remotePort,
                        dstPort = clientPort,
                        seqNumber = serverSeq,
                        ackNumber = serverAck,
                        flags = TcpPacket.FLAG_SYN or TcpPacket.FLAG_ACK,
                        mss = 1360
                    )
                    tunWriter(synAckPacket)
                    serverSeq++ // SYN consumes 1 sequence number
                    
                    // 3. Connect to SOCKS5 server in background
                    connectToSocks()
                }
            }
            TcpState.SYN_RECEIVED -> {
                if (packet.isACK) {
                    // 3-way handshake complete
                    serverAck = packet.sequenceNumber
                    state = TcpState.ESTABLISHED
                    
                    // If client sent data inside the ACK packet
                    if (packet.payloadLength > 0) {
                        handleDataPayload(packet)
                    }
                }
            }
            TcpState.ESTABLISHED -> {
                if (packet.isFIN) {
                    // Client wants to close connection
                    val nextAck = packet.sequenceNumber + 1
                    if (nextAck > serverAck) {
                        serverAck = nextAck
                    }
                    state = TcpState.CLOSE_WAIT
                    
                    // Send ACK to FIN
                    val ackPacket = TcpPacket.buildPacket(
                        srcIp = remoteIp,
                        dstIp = clientIp,
                        srcPort = remotePort,
                        dstPort = clientPort,
                        seqNumber = serverSeq,
                        ackNumber = serverAck,
                        flags = TcpPacket.FLAG_ACK
                    )
                    tunWriter(ackPacket)
                    
                    // Close SOCKS connection
                    closeSocks()
                    
                    // Send FIN back to client to complete closing
                    sendFinToClient()
                } else if (packet.isACK) {
                    if (packet.payloadLength > 0) {
                        handleDataPayload(packet)
                    }
                }
            }
            TcpState.CLOSE_WAIT -> {
                // Already closed SOCKS, waiting to clean up
            }
            TcpState.LAST_ACK -> {
                if (packet.isACK && packet.acknowledgmentNumber >= serverSeq) {
                    state = TcpState.CLOSED
                    close()
                }
            }
            TcpState.CLOSED -> {
                // Do nothing
            }
        }
    }

    private fun handleDataPayload(packet: TcpPacket) {
        val payload = packet.getPayload()
        if (payload.isNotEmpty()) {
            synchronized(this) {
                if (writeChannel.trySend(payload).isFailure) {
                    // Backpressure: do not ACK so client TCP stack slows down and retransmits
                    return
                }
                val nextAck = packet.sequenceNumber + payload.size
                if (nextAck > serverAck) {
                    serverAck = nextAck
                }

                // Inform client immediately that we got the data.
                sendAckToClient()

                // Update traffic counters
                com.example.socks5vpn.service.Socks5VpnService.totalBytesSent.addAndGet(payload.size.toLong())
            }
        }
    }

    private fun sendAckToClient() {
        val ackPacket = TcpPacket.buildPacket(
            srcIp = remoteIp,
            dstIp = clientIp,
            srcPort = remotePort,
            dstPort = clientPort,
            seqNumber = serverSeq,
            ackNumber = serverAck,
            flags = TcpPacket.FLAG_ACK
        )
        try {
            tunWriter(ackPacket)
        } catch (e: Exception) {}
    }

    private fun connectToSocks() {
        scope.launch(Dispatchers.IO) {
            var socket: java.net.Socket? = null
            var lastException: Exception? = null
            val maxRetries = 3
            val retryDelayMs = 250L

            for (attempt in 1..maxRetries) {
                if (state == TcpState.CLOSED) return@launch
                try {
                    // 传入 8000ms 的安全读取超时，容忍移动网络下的公网握手延迟，杜绝误判与假死重启
                    socket = Socks5Client.establishTunnel(
                        socksHost = socksHost,
                        socksPort = socksPort,
                        targetHost = remoteHost,
                        targetPort = remotePort,
                        username = socksUser,
                        password = socksPass,
                        timeoutMs = 8000
                    )
                    lastException = null
                    break
                } catch (e: java.net.ConnectException) {
                    // 仅在本地 SOCKS5 端口未就绪（连接被拒）时执行极速静默重试，跨越 Hysteria 重启间隙
                    lastException = e
                    Log.w(TAG, "[$key] SOCKS5 port connection refused (attempt $attempt/$maxRetries). Hysteria might be restarting. Retrying in ${retryDelayMs}ms...")
                    delay(retryDelayMs)
                } catch (e: Exception) {
                    // 如果是其他网络错误（如 DNS 超时、公网握手超时），立即宣告失败以避免网络阻塞
                    lastException = e
                    break
                }
            }

            if (socket != null) {
                synchronized(this@TcpSession) {
                    if (state == TcpState.CLOSED) {
                        try { socket.close() } catch (e: Exception) {}
                        return@launch
                    }
                    socksSocket = socket
                    socksOutput = socket.getOutputStream()
                    socksInput = socket.getInputStream()
                }
                startSocksReading()
                startSocksWriting()
            } else {
                Log.e(TAG, "[$key] SOCKS5 connection failed via $socksHost:$socksPort. Error: ${lastException?.message}")
                sendRstToClient()
            }
        }
    }

    private fun startSocksWriting() {
        writingJob = scope.launch(Dispatchers.IO) {
            try {
                val out = socksOutput
                if (out != null) {
                    for (data in writeChannel) {
                        out.write(data)
                        // Drain any immediately queued chunks before flushing to cut syscall overhead
                        while (true) {
                            val next = writeChannel.tryReceive().getOrNull() ?: break
                            out.write(next)
                        }
                        out.flush()
                        lastActiveMs = System.currentTimeMillis()
                    }
                }
            } catch (e: Exception) {
                if (state == TcpState.ESTABLISHED) {
                    Log.e(TAG, "[$key] Socks write error: ${e.message}")
                    sendRstToClient()
                }
            }
        }
    }

    private fun startSocksReading() {
        readingJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(65536)
            try {
                val input = socksInput
                while (isActive && state != TcpState.CLOSED && input != null) {
                    val read = input.read(buffer)
                    if (read < 0) {
                        // EOF from remote SOCKS
                        closeFromRemote()
                        break
                    }
                    if (read > 0) {
                        lastActiveMs = System.currentTimeMillis()
                        sendDataToClient(buffer, read)
                    }
                }
            } catch (e: Exception) {
                if (state == TcpState.ESTABLISHED || state == TcpState.SYN_RECEIVED) {
                    Log.e(TAG, "[$key] Socks read error: ${e.message}")
                    sendRstToClient()
                }
            }
        }
    }

    private fun sendDataToClient(data: ByteArray, length: Int) {
        synchronized(this) {
            if (state != TcpState.ESTABLISHED) return

            lastActiveMs = System.currentTimeMillis()

            // Update traffic counters
            com.example.socks5vpn.service.Socks5VpnService.totalBytesReceived.addAndGet(length.toLong())
            
            val maxPayloadSize = 1360 // TUN MTU (1400) - IPv4 header (20) - TCP header (20)
            var offset = 0
            while (offset < length) {
                val chunkSize = Math.min(maxPayloadSize, length - offset)
                
                // Build TCP PSH-ACK packet
                val packetBytes = TcpPacket.buildPacket(
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seqNumber = serverSeq,
                    ackNumber = serverAck,
                    flags = TcpPacket.FLAG_PSH or TcpPacket.FLAG_ACK,
                    payload = data,
                    payloadOffset = offset,
                    payloadLength = chunkSize
                )
                
                try {
                    tunWriter(packetBytes)
                } catch (e: Exception) {
                    Log.e(TAG, "[$key] Failed to write payload chunk: ${e.message}")
                    break
                }
                serverSeq += chunkSize
                offset += chunkSize
            }
        }
    }

    private fun sendFinToClient() {
        synchronized(this) {
            state = TcpState.LAST_ACK
            val finPacket = TcpPacket.buildPacket(
                srcIp = remoteIp,
                dstIp = clientIp,
                srcPort = remotePort,
                dstPort = clientPort,
                seqNumber = serverSeq,
                ackNumber = serverAck,
                flags = TcpPacket.FLAG_FIN or TcpPacket.FLAG_ACK
            )
            tunWriter(finPacket)
            serverSeq++ // FIN consumes 1 seq
        }
    }

    private fun closeFromRemote() {
        synchronized(this) {
            if (state == TcpState.ESTABLISHED) {
                sendFinToClient()
            }
        }
    }

    private fun sendRstToClient() {
        synchronized(this) {
            if (state == TcpState.CLOSED) return
            
            val rstPacket = TcpPacket.buildPacket(
                srcIp = remoteIp,
                dstIp = clientIp,
                srcPort = remotePort,
                dstPort = clientPort,
                seqNumber = serverSeq,
                ackNumber = serverAck,
                flags = TcpPacket.FLAG_RST or TcpPacket.FLAG_ACK
            )
            try {
                tunWriter(rstPacket)
            } catch (e: Exception) {}
            close()
        }
    }

    private fun closeSocks() {
        writeChannel.close()
        writingJob?.cancel()
        writingJob = null
        readingJob?.cancel()
        readingJob = null
        try { socksInput?.close() } catch (e: Exception) {}
        try { socksOutput?.close() } catch (e: Exception) {}
        try { socksSocket?.close() } catch (e: Exception) {}
        socksInput = null
        socksOutput = null
        socksSocket = null
    }

    fun close() {
        synchronized(this) {
            state = TcpState.CLOSED
            closeSocks()
            onClose()
        }
    }
}
