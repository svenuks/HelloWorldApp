package com.example.socks5vpn.protocol

/**
 * Computes exact public IPv4 CIDR routes covering 0.0.0.0/0 minus excluded private/local subnets.
 * Used for LAN bypass on Android 12 and below (API < 33) where VpnService.Builder.excludeRoute is unavailable.
 */
object Ipv4CidrUtils {
    private const val MAX_IPV4 = 0xFFFFFFFFL

    fun excludeSubnets(excludedCidrs: List<String>): List<Pair<String, Int>> {
        val excluded = excludedCidrs
            .map { cidrToRange(it) }
            .sortedBy { it.first }

        val remaining = mutableListOf<LongRange>()
        var cursor = 0L
        for (range in excluded) {
            if (range.first > cursor) {
                remaining += cursor until range.first
            }
            if (range.last + 1 > cursor) {
                cursor = range.last + 1
            }
        }
        if (cursor <= MAX_IPV4) {
            remaining += cursor..MAX_IPV4
        }

        val result = mutableListOf<Pair<String, Int>>()
        for (range in remaining) {
            result += rangeToCidrs(range.first, range.last)
        }
        return result
    }

    internal fun cidrToRange(cidr: String): LongRange {
        val parts = cidr.split("/", limit = 2)
        val ip = ipToLong(parts[0])
        val prefix = if (parts.size == 2) parts[1].toInt() else 32
        val mask = if (prefix == 0) 0L else (MAX_IPV4 shl (32 - prefix)) and MAX_IPV4
        val start = ip and mask
        val end = start or (mask.inv() and MAX_IPV4)
        return start..end
    }

    internal fun rangeToCidrs(startIp: Long, endIp: Long): List<Pair<String, Int>> {
        val cidrs = mutableListOf<Pair<String, Int>>()
        var start = startIp
        while (start <= endIp) {
            var maxSize = 32
            while (maxSize > 0) {
                val mask = (MAX_IPV4 shl (32 - (maxSize - 1))) and MAX_IPV4
                if ((start and mask) != start) break
                maxSize--
            }
            val remaining = endIp - start + 1
            var prefix = maxSize
            while (prefix < 32) {
                val blockSize = 1L shl (32 - prefix)
                if (blockSize <= remaining) break
                prefix++
            }
            cidrs += longToIp(start) to prefix
            start += 1L shl (32 - prefix)
        }
        return cidrs
    }

    internal fun ipToLong(ip: String): Long {
        val octets = ip.split(".")
        require(octets.size == 4) { "Invalid IPv4: $ip" }
        var value = 0L
        for (octet in octets) {
            val part = octet.toLong()
            require(part in 0..255) { "Invalid octet in IPv4: $ip" }
            value = (value shl 8) or part
        }
        return value
    }

    internal fun longToIp(value: Long): String {
        return "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}.${(value shr 8) and 0xFF}.${value and 0xFF}"
    }
}
