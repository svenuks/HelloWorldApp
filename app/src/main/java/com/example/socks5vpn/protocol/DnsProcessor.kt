package com.example.socks5vpn.protocol

import android.util.Log
import android.util.AtomicFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object DnsProcessor {
    private const val TAG = "DnsProcessor"
    private const val MAX_CACHE_SIZE = 2048
    private const val SAVED_HOT_ENTRY_LIMIT = 256
    private const val ACTIVE_HOT_ENTRY_LIMIT = 128
    private const val KEEPALIVE_INTERVAL_MS = 120_000L
    private const val PRE_REFRESH_WINDOW_MS = 30_000L
    private const val PREHEAT_CONCURRENCY = 8
    private const val MAX_POOL_PER_SERVER = 8
    private const val HOT_STATS_SAVE_INTERVAL_MS = 60L * 60L * 1000L
    private const val CACHE_EVICT_PERCENT = 20

    private data class CacheEntry(
        val responsePayload: ByteArray,
        val queryPayload: ByteArray,
        val cachedAtMs: Long,
        val lastAccessMs: Long,
        val expireAtMs: Long,
        val hitCount: Long,
        val ttlOffsets: IntArray
    )

    internal data class CacheMetadata(
        val lifetimeSeconds: Long,
        val ttlOffsets: IntArray
    )

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val dnsCache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlightQueries = ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<(ByteArray) -> Unit>>()
    private val dnsSocketPools = ConcurrentHashMap<String, ArrayDeque<Socket>>()
    private val keepAliveRunning = AtomicBoolean(false)
    private val hotStatsSaveRunning = AtomicBoolean(false)
    private val hotStatsLock = Any()
    @Volatile private var lastKeepAliveMs = 0L
    @Volatile private var lastHotStatsSaveMs = 0L
    @Volatile private var hotStatsFile: File? = null

    data class HotEntry(
        val domain: String,
        val qType: Int,
        val hitCount: Long,
        val lastAccessMs: Long
    )

    fun processDnsPacket(packetData: ByteArray, packetLength: Int, tunWriter: (ByteArray) -> Unit) {
        try {
            maybeSaveHotStats()
            maybeKeepAliveHotEntries()
            if (packetLength < 28) return
            val ipHl = (packetData[0].toInt() and 0x0F) * 4
            val srcIp = getIpAddressString(packetData, 12)
            val dstIp = getIpAddressString(packetData, 16)

            val udpOffset = ipHl
            val srcPort = ((packetData[udpOffset].toInt() and 0xFF) shl 8) or (packetData[udpOffset + 1].toInt() and 0xFF)
            val dstPort = ((packetData[udpOffset + 2].toInt() and 0xFF) shl 8) or (packetData[udpOffset + 3].toInt() and 0xFF)
            val udpLen = ((packetData[udpOffset + 4].toInt() and 0xFF) shl 8) or (packetData[udpOffset + 5].toInt() and 0xFF)

            val dnsOffset = udpOffset + 8
            val dnsLen = udpLen - 8
            if (dnsLen <= 12 || dnsOffset + dnsLen > packetLength) return

            val dnsPayload = packetData.copyOfRange(dnsOffset, dnsOffset + dnsLen)
            val domain = parseDomainName(dnsPayload, 12)
            if (domain.isEmpty()) return

            val qType = parseQueryType(dnsPayload) ?: return
            val clientTxId = ((dnsPayload[0].toInt() and 0xFF) shl 8) or (dnsPayload[1].toInt() and 0xFF)
            val cacheKey = cacheKey(domain, qType)
            val cached = dnsCache[cacheKey]
            if (cached != null) {
                val now = System.currentTimeMillis()
                if (now < cached.expireAtMs) {
                    val updated = cached.copy(
                        lastAccessMs = now,
                        hitCount = cached.hitCount + 1
                    )
                    dnsCache[cacheKey] = updated

                    val response = responseWithRemainingTtl(cached, now)
                    response[0] = (clientTxId shr 8).toByte()
                    response[1] = (clientTxId and 0xFF).toByte()
                    sendDnsUdpResponse(srcIp, srcPort, dstIp, dstPort, response, tunWriter)
                    return
                }
                dnsCache.remove(cacheKey, cached)
            }

            queryDnsOverTcp(srcIp, srcPort, dstIp, dstPort, dnsPayload, cacheKey, tunWriter)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to process DNS packet: ${e.message}")
        }
    }

    fun startHotStatsPersistence(file: File) {
        hotStatsFile = file
        lastHotStatsSaveMs = System.currentTimeMillis()
    }

    fun stopHotStatsPersistence(file: File) {
        saveHotStats(file)
        if (hotStatsFile == file) hotStatsFile = null
    }

    fun saveHotStats(file: File) {
        synchronized(hotStatsLock) {
            saveHotStatsLocked(file)
        }
    }

    private fun saveHotStatsLocked(file: File) {
        try {
            val sessionHits = dnsCache.mapValues { it.value.hitCount }
            val merged = mergedHotStats(file)

            val lines = merged.values
                .sortedWith(
                    compareByDescending<HotStat> { it.hitCount }
                        .thenByDescending { it.lastAccessMs }
                )
                .take(SAVED_HOT_ENTRY_LIMIT)
                .map { stat ->
                    "${stat.domain}\t${stat.qType}\t${stat.hitCount}\t${stat.lastAccessMs}"
                }

            if (lines.isEmpty()) return
            file.parentFile?.mkdirs()
            writeHotStatsAtomically(file, lines.joinToString(separator = "\n"))

            // Persisted hits become the new baseline; retain only hits that raced with this save.
            sessionHits.forEach { (key, savedHits) ->
                dnsCache.computeIfPresent(key) { _, current ->
                    current.copy(hitCount = (current.hitCount - savedHits).coerceAtLeast(0L))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save DNS hot stats: ${e.message}")
        }
    }

    fun getHotEntries(file: File): List<HotEntry> {
        return synchronized(hotStatsLock) {
            mergedHotStats(file).values
                .sortedWith(
                    compareByDescending<HotStat> { it.hitCount }
                        .thenByDescending { it.lastAccessMs }
                )
                .take(SAVED_HOT_ENTRY_LIMIT)
                .map { HotEntry(it.domain, it.qType, it.hitCount, it.lastAccessMs) }
        }
    }

    private fun maybeSaveHotStats() {
        val file = hotStatsFile ?: return
        val now = System.currentTimeMillis()
        if (now - lastHotStatsSaveMs < HOT_STATS_SAVE_INTERVAL_MS) return
        if (!hotStatsSaveRunning.compareAndSet(false, true)) return
        lastHotStatsSaveMs = now

        scope.launch {
            try {
                saveHotStats(file)
            } finally {
                hotStatsSaveRunning.set(false)
            }
        }
    }

    private fun writeHotStatsAtomically(file: File, content: String) {
        val atomicFile = AtomicFile(file)
        var output: FileOutputStream? = null
        try {
            output = atomicFile.startWrite()
            output.write(content.toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(output)
        } catch (e: Exception) {
            if (output != null) atomicFile.failWrite(output)
            throw e
        }
    }

    private fun mergedHotStats(file: File): LinkedHashMap<String, HotStat> {
        val merged = LinkedHashMap<String, HotStat>()
        try {
            if (file.exists()) {
                file.readLines().mapNotNull(::parseHotStatLine).forEach { stat ->
                    merged[cacheKey(stat.domain, stat.qType)] = stat
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read DNS hot stats: ${e.message}")
        }

        dnsCache.entries.forEach { (key, entry) ->
            val separator = key.lastIndexOf('#')
            if (separator <= 0 || separator == key.lastIndex) return@forEach
            val domain = key.substring(0, separator)
            val qType = key.substring(separator + 1).toIntOrNull() ?: return@forEach
            val old = merged[key]
            merged[key] = HotStat(
                domain = domain,
                qType = qType,
                hitCount = (old?.hitCount ?: 0L) + entry.hitCount,
                lastAccessMs = maxOf(old?.lastAccessMs ?: 0L, entry.lastAccessMs)
            )
        }
        return merged
    }

    fun preheatFromSavedStats(file: File) {
        if (!file.exists()) return
        if (!keepAliveRunning.compareAndSet(false, true)) return

        scope.launch {
            val startedAt = System.currentTimeMillis()
            try {
                val hotStats = file.readLines()
                    .asSequence()
                    .mapNotNull { parseHotStatLine(it) }
                    .sortedWith(
                        compareByDescending<HotStat> { it.hitCount }
                            .thenByDescending { it.lastAccessMs }
                    )
                    .take(ACTIVE_HOT_ENTRY_LIMIT)
                    .toList()

                val toWarm = hotStats.filter { stat ->
                    val cached = dnsCache[cacheKey(stat.domain, stat.qType)]
                    cached == null || System.currentTimeMillis() + PRE_REFRESH_WINDOW_MS >= cached.expireAtMs
                }

                val semaphore = Semaphore(PREHEAT_CONCURRENCY)
                val succeeded = AtomicInteger(0)
                toWarm.map { stat ->
                    async {
                        semaphore.withPermit {
                            val key = cacheKey(stat.domain, stat.qType)
                            val queryPayload = buildDnsQuery(stat.domain, stat.qType)
                            val response = queryDnsRace(queryPayload) ?: return@withPermit
                            cacheDnsResponse(key, queryPayload, response, 0L)
                            succeeded.incrementAndGet()
                        }
                    }
                }.awaitAll()

                val elapsedMs = System.currentTimeMillis() - startedAt
                Log.i(TAG, "DNS preheat done: ${succeeded.get()}/${toWarm.size} in ${elapsedMs}ms")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to preheat DNS hot stats: ${e.message}")
            } finally {
                keepAliveRunning.set(false)
            }
        }
    }

    private fun queryDnsOverTcp(
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int,
        dnsPayload: ByteArray,
        cacheKey: String,
        tunWriter: (ByteArray) -> Unit
    ) {
        val clientTxId = ((dnsPayload[0].toInt() and 0xFF) shl 8) or (dnsPayload[1].toInt() and 0xFF)
        val callback: (ByteArray) -> Unit = { rawResp ->
            val resp = rawResp.copyOf()
            resp[0] = (clientTxId shr 8).toByte()
            resp[1] = (clientTxId and 0xFF).toByte()
            sendDnsUdpResponse(srcIp, srcPort, dstIp, dstPort, resp, tunWriter)
        }

        // Single-flight: merge concurrent lookups for the same cacheKey into one upstream race.
        var isLeader = false
        inFlightQueries.compute(cacheKey) { _, existing ->
            if (existing == null) {
                isLeader = true
                java.util.concurrent.ConcurrentLinkedQueue<(ByteArray) -> Unit>().apply { add(callback) }
            } else {
                existing.add(callback)
                existing
            }
        }
        if (!isLeader) return

        scope.launch {
            val response = try {
                queryDnsRace(dnsPayload)
            } finally {
                // Keep reference removed only after retrieving all waiters below
            }
            val waiters = inFlightQueries.remove(cacheKey).orEmpty()
            if (response != null) {
                cacheDnsResponse(cacheKey, dnsPayload, response, 1L)
                for (waiter in waiters) {
                    waiter(response)
                }
            }
        }
    }

    private suspend fun queryDnsRace(dnsPayload: ByteArray): ByteArray? {
        val servers = listOf("1.1.1.1", "8.8.8.8")
        val winner = CompletableDeferred<ByteArray?>()
        val remaining = AtomicInteger(servers.size)
        val jobs = servers.map { server ->
            scope.launch {
                val res = queryOneDnsServer(server, dnsPayload)
                if (res != null) {
                    winner.complete(res)
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        return result
    }


    private fun cacheDnsResponse(
        cacheKey: String,
        queryPayload: ByteArray,
        responsePayload: ByteArray,
        initialHitCount: Long
    ) {
        val now = System.currentTimeMillis()
        val metadata = parseCacheMetadata(responsePayload) ?: return
        val existing = dnsCache[cacheKey]
        if (existing == null && dnsCache.size >= MAX_CACHE_SIZE) {
            evictWhenFull(now)
        }

        dnsCache[cacheKey] = CacheEntry(
            responsePayload = responsePayload.copyOf(),
            queryPayload = queryPayload.copyOf(),
            cachedAtMs = now,
            lastAccessMs = now,
            expireAtMs = expirationTime(now, metadata.lifetimeSeconds),
            hitCount = existing?.hitCount ?: initialHitCount,
            ttlOffsets = metadata.ttlOffsets
        )
    }

    private fun evictWhenFull(now: Long) {
        dnsCache.entries.removeIf { now >= it.value.expireAtMs }
        if (dnsCache.size < MAX_CACHE_SIZE) return

        val removeCount = maxOf(1, dnsCache.size * CACHE_EVICT_PERCENT / 100)
        val keysToRemove = dnsCache.entries
            .sortedBy { it.value.expireAtMs }
            .take(removeCount)
            .map { it.key }

        for (key in keysToRemove) {
            dnsCache.remove(key)
        }
    }

    private fun maybeKeepAliveHotEntries() {
        val now = System.currentTimeMillis()
        if (now - lastKeepAliveMs < KEEPALIVE_INTERVAL_MS) return
        if (!keepAliveRunning.compareAndSet(false, true)) return
        lastKeepAliveMs = now

        scope.launch {
            try {
                val expiringHotEntries = dnsCache.entries
                    .sortedWith(
                        compareByDescending<Map.Entry<String, CacheEntry>> { it.value.hitCount }
                            .thenByDescending { it.value.lastAccessMs }
                    )
                    .take(ACTIVE_HOT_ENTRY_LIMIT)
                    .filter { now + PRE_REFRESH_WINDOW_MS >= it.value.expireAtMs }

                val semaphore = Semaphore(PREHEAT_CONCURRENCY)
                expiringHotEntries.map { (key, entry) ->
                    async {
                        semaphore.withPermit {
                            val response = queryDnsRace(entry.queryPayload) ?: return@withPermit
                            val metadata = parseCacheMetadata(response) ?: return@withPermit
                            val refreshedAt = System.currentTimeMillis()
                            dnsCache.computeIfPresent(key) { _, current ->
                                if (current.expireAtMs > refreshedAt + PRE_REFRESH_WINDOW_MS) {
                                    current
                                } else {
                                    current.copy(
                                        responsePayload = response.copyOf(),
                                        cachedAtMs = refreshedAt,
                                        expireAtMs = expirationTime(refreshedAt, metadata.lifetimeSeconds),
                                        ttlOffsets = metadata.ttlOffsets
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()
            } finally {
                keepAliveRunning.set(false)
            }
        }
    }

    internal fun parseCacheMetadata(response: ByteArray): CacheMetadata? {
        if (response.size < 12) return null
        if (response[2].toInt() and 0x80 == 0 || response[2].toInt() and 0x02 != 0) return null
        val responseCode = response[3].toInt() and 0x0F
        if (responseCode != 0 && responseCode != 3) return null

        val questionCount = readUInt16(response, 4)
        val answerCount = readUInt16(response, 6)
        val authorityCount = readUInt16(response, 8)
        val additionalCount = readUInt16(response, 10)
        var offset = 12
        var queryType: Int? = null

        repeat(questionCount) { questionIndex ->
            offset = skipDnsName(response, offset) ?: return null
            if (offset + 4 > response.size) return null
            if (questionIndex == 0) queryType = readUInt16(response, offset)
            offset += 4
        }

        val answerTtls = ArrayList<Long>(answerCount)
        val answerTypes = ArrayList<Int>(answerCount)
        val recordTtls = ArrayList<Long>(answerCount + authorityCount + additionalCount)
        val negativeTtls = ArrayList<Long>()
        val ttlOffsets = ArrayList<Int>(answerCount + authorityCount + additionalCount)
        val recordCount = answerCount + authorityCount + additionalCount

        repeat(recordCount) { recordIndex ->
            offset = skipDnsName(response, offset) ?: return null
            if (offset + 10 > response.size) return null

            val type = readUInt16(response, offset)
            val ttlOffset = offset + 4
            val ttl = readUInt32(response, ttlOffset)
            val dataLength = readUInt16(response, offset + 8)
            val dataOffset = offset + 10
            val dataEnd = dataOffset + dataLength
            if (dataEnd > response.size) return null

            // OPT uses this field for flags rather than a cache TTL.
            if (type != 41) {
                ttlOffsets += ttlOffset
                recordTtls += ttl
            }
            if (recordIndex < answerCount) {
                answerTtls += ttl
                answerTypes += type
            }

            val isAuthorityRecord = recordIndex >= answerCount &&
                recordIndex < answerCount + authorityCount
            if (isAuthorityRecord && type == 6) {
                parseSoaMinimum(response, dataOffset, dataEnd)?.let { minimum ->
                    negativeTtls += minOf(ttl, minimum)
                }
            }
            offset = dataEnd
        }

        val hasRequestedAnswer = queryType == 255 || answerTypes.contains(queryType)
        val isNegativeResponse = responseCode == 3 || !hasRequestedAnswer
        val lifetime = if (isNegativeResponse) {
            negativeTtls.minOrNull()
        } else {
            recordTtls.minOrNull()
        } ?: return null

        if (lifetime <= 0L) return null
        return CacheMetadata(lifetime, ttlOffsets.toIntArray())
    }

    private fun parseSoaMinimum(data: ByteArray, start: Int, end: Int): Long? {
        var offset = skipDnsName(data, start) ?: return null
        if (offset > end) return null
        offset = skipDnsName(data, offset) ?: return null
        if (offset + 20 > end) return null
        return readUInt32(data, offset + 16)
    }

    private fun skipDnsName(data: ByteArray, start: Int): Int? {
        var offset = start
        while (offset < data.size) {
            val length = data[offset].toInt() and 0xFF
            when {
                length == 0 -> return offset + 1
                length and 0xC0 == 0xC0 -> {
                    if (offset + 1 >= data.size) return null
                    return offset + 2
                }
                length and 0xC0 != 0 || length > 63 -> return null
                offset + 1 + length > data.size -> return null
                else -> offset += length + 1
            }
        }
        return null
    }

    private fun responseWithRemainingTtl(entry: CacheEntry, now: Long): ByteArray {
        val elapsedSeconds = ((now - entry.cachedAtMs).coerceAtLeast(0L) / 1000L)
        return responseWithElapsedTtl(entry.responsePayload, entry.ttlOffsets, elapsedSeconds)
    }

    internal fun responseWithElapsedTtl(
        source: ByteArray,
        ttlOffsets: IntArray,
        elapsedSeconds: Long
    ): ByteArray {
        val response = source.copyOf()
        for (offset in ttlOffsets) {
            val remaining = (readUInt32(response, offset) - elapsedSeconds).coerceAtLeast(0L)
            writeUInt32(response, offset, remaining)
        }
        return response
    }

    private fun expirationTime(now: Long, lifetimeSeconds: Long): Long {
        val lifetimeMs = if (lifetimeSeconds > (Long.MAX_VALUE - now) / 1000L) {
            Long.MAX_VALUE - now
        } else {
            lifetimeSeconds * 1000L
        }
        return now + lifetimeMs
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or
            (data[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    private fun writeUInt32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    private data class HotStat(
        val domain: String,
        val qType: Int,
        val hitCount: Long,
        val lastAccessMs: Long
    )

    private fun parseHotStatLine(line: String): HotStat? {
        val parts = line.split('\t')
        if (parts.size != 4) return null
        val domain = parts[0].trim().lowercase(Locale.ROOT)
        if (domain.isEmpty()) return null
        return HotStat(
            domain = domain,
            qType = parts[1].toIntOrNull() ?: return null,
            hitCount = parts[2].toLongOrNull() ?: return null,
            lastAccessMs = parts[3].toLongOrNull() ?: return null
        )
    }

    internal fun cacheKey(domain: String, qType: Int): String {
        return "${domain.lowercase(Locale.ROOT)}#$qType"
    }

    private fun buildDnsQuery(domain: String, qType: Int): ByteArray {
        val labels = domain.trim('.').split('.').filter { it.isNotEmpty() }
        val querySize = 12 + labels.sumOf { it.length + 1 } + 1 + 4
        val query = ByteArray(querySize)
        query[0] = 0x12
        query[1] = 0x34
        query[2] = 0x01
        query[3] = 0x00
        query[4] = 0x00
        query[5] = 0x01

        var offset = 12
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            query[offset++] = bytes.size.toByte()
            System.arraycopy(bytes, 0, query, offset, bytes.size)
            offset += bytes.size
        }
        query[offset++] = 0x00
        query[offset++] = ((qType shr 8) and 0xFF).toByte()
        query[offset++] = (qType and 0xFF).toByte()
        query[offset++] = 0x00
        query[offset] = 0x01
        return query
    }
    private fun borrowDnsSocket(dnsServer: String): Socket? {
        val pool = dnsSocketPools[dnsServer] ?: return null
        synchronized(pool) {
            while (pool.isNotEmpty()) {
                val s = pool.removeFirst()
                if (!s.isClosed && s.isConnected) return s
                try { s.close() } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun returnDnsSocket(dnsServer: String, socket: Socket) {
        if (socket.isClosed || !socket.isConnected) {
            try { socket.close() } catch (_: Exception) {}
            return
        }
        val pool = dnsSocketPools.computeIfAbsent(dnsServer) { ArrayDeque() }
        synchronized(pool) {
            if (pool.size < MAX_POOL_PER_SERVER) {
                pool.addLast(socket)
            } else {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun queryOneDnsServer(dnsServer: String, dnsPayload: ByteArray): ByteArray? {
        // Reuse a pooled DNS-over-TCP socket first; fall back to a fresh tunnel once if stale.
        val pooled = borrowDnsSocket(dnsServer)
        if (pooled != null) {
            val res = sendDnsQueryOnSocket(pooled, dnsPayload)
            if (res != null) {
                returnDnsSocket(dnsServer, pooled)
                return res
            }
            try { pooled.close() } catch (_: Exception) {}
        }

        val fresh = try {
            Socks5Client.establishTunnel(
                socksHost = "127.0.0.1",
                socksPort = 1088,
                targetHost = dnsServer,
                targetPort = 53,
                timeoutMs = 3000
            )
        } catch (_: Exception) {
            return null
        }

        val res = sendDnsQueryOnSocket(fresh, dnsPayload)
        if (res != null) {
            returnDnsSocket(dnsServer, fresh)
        } else {
            try { fresh.close() } catch (_: Exception) {}
        }
        return res
    }

    private fun sendDnsQueryOnSocket(socket: Socket, dnsPayload: ByteArray): ByteArray? {
        return try {
            val out = socket.getOutputStream()
            val inp = socket.getInputStream()
            val request = ByteArray(2 + dnsPayload.size)
            request[0] = ((dnsPayload.size shr 8) and 0xFF).toByte()
            request[1] = (dnsPayload.size and 0xFF).toByte()
            System.arraycopy(dnsPayload, 0, request, 2, dnsPayload.size)

            out.write(request)
            out.flush()

            socket.soTimeout = 3000
            val lenBuf = ByteArray(2)
            if (readFully(inp, lenBuf) != 2) return null
            val respLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
            if (respLen <= 0 || respLen > 4096) return null

            val respBuf = ByteArray(respLen)
            if (readFully(inp, respBuf) != respLen) return null
            respBuf
        } catch (_: Exception) {
            null
        }
    }

    private fun readFully(inp: InputStream, buf: ByteArray): Int {
        var count = 0
        while (count < buf.size) {
            val read = inp.read(buf, count, buf.size - count)
            if (read < 0) break
            count += read
        }
        return count
    }

    private fun sendDnsUdpResponse(
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int,
        responsePayload: ByteArray,
        tunWriter: (ByteArray) -> Unit
    ) {
        val ipHeaderLen = 20
        val udpHeaderLen = 8
        val totalLen = ipHeaderLen + udpHeaderLen + responsePayload.size
        val responsePacket = ByteArray(totalLen)

        responsePacket[0] = 0x45
        responsePacket[2] = ((totalLen shr 8) and 0xFF).toByte()
        responsePacket[3] = (totalLen and 0xFF).toByte()
        val ipId = (Math.random() * 65535).toInt()
        responsePacket[4] = ((ipId shr 8) and 0xFF).toByte()
        responsePacket[5] = (ipId and 0xFF).toByte()
        responsePacket[6] = 0x40
        responsePacket[8] = 64
        responsePacket[9] = 17
        writeIpStringToBytes(dstIp, responsePacket, 12)
        writeIpStringToBytes(srcIp, responsePacket, 16)

        val ipChecksum = ChecksumUtils.calculateChecksum(responsePacket, 0, ipHeaderLen)
        responsePacket[10] = ((ipChecksum.toInt() shr 8) and 0xFF).toByte()
        responsePacket[11] = (ipChecksum.toInt() and 0xFF).toByte()

        responsePacket[20] = ((dstPort shr 8) and 0xFF).toByte()
        responsePacket[21] = (dstPort and 0xFF).toByte()
        responsePacket[22] = ((srcPort shr 8) and 0xFF).toByte()
        responsePacket[23] = (srcPort and 0xFF).toByte()
        val udpLength = udpHeaderLen + responsePayload.size
        responsePacket[24] = ((udpLength shr 8) and 0xFF).toByte()
        responsePacket[25] = (udpLength and 0xFF).toByte()
        System.arraycopy(responsePayload, 0, responsePacket, ipHeaderLen + udpHeaderLen, responsePayload.size)
        tunWriter(responsePacket)
    }

    private fun parseDomainName(dnsPayload: ByteArray, startOffset: Int): String {
        val result = StringBuilder()
        var offset = startOffset
        while (offset < dnsPayload.size) {
            val length = dnsPayload[offset].toInt() and 0xFF
            if (length == 0) break
            if (offset > startOffset) result.append('.')
            if (offset + 1 + length > dnsPayload.size) return ""
            repeat(length) { index ->
                result.append((dnsPayload[offset + 1 + index].toInt() and 0xFF).toChar())
            }
            offset += length + 1
        }
        return result.toString()
    }

    private fun parseQueryType(dnsPayload: ByteArray): Int? {
        var offset = 12
        while (offset < dnsPayload.size) {
            val length = dnsPayload[offset].toInt() and 0xFF
            if (length == 0) {
                offset++
                break
            }
            if (offset + 1 + length > dnsPayload.size) return null
            offset += length + 1
        }
        if (offset + 4 > dnsPayload.size) return null
        return ((dnsPayload[offset].toInt() and 0xFF) shl 8) or
                (dnsPayload[offset + 1].toInt() and 0xFF)
    }

    private fun getIpAddressString(data: ByteArray, offset: Int): String {
        return "${data[offset].toInt() and 0xFF}.${data[offset + 1].toInt() and 0xFF}." +
                "${data[offset + 2].toInt() and 0xFF}.${data[offset + 3].toInt() and 0xFF}"
    }

    private fun writeIpStringToBytes(ip: String, destination: ByteArray, offset: Int) {
        val parts = ip.split('.')
        for (index in 0..3) {
            destination[offset + index] = parts[index].toInt().toByte()
        }
    }
}
