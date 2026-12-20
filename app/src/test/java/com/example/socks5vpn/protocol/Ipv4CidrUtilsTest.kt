package com.example.socks5vpn.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ipv4CidrUtilsTest {
    @Test
    fun excludesPrivateSubnetsExactly() {
        val excluded = listOf(
            "10.0.0.0/8",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.168.0.0/16"
        )
        val cidrs = Ipv4CidrUtils.excludeSubnets(excluded)
        val ranges = cidrs.map { (ip, prefix) -> Ipv4CidrUtils.cidrToRange("$ip/$prefix") }

        fun isRouted(ip: String): Boolean {
            val v = Ipv4CidrUtils.ipToLong(ip)
            return ranges.any { v in it }
        }

        // Public IPs must be routed
        assertTrue(isRouted("1.1.1.1"))
        assertTrue(isRouted("8.8.8.8"))
        assertTrue(isRouted("9.255.255.255"))
        assertTrue(isRouted("11.0.0.0"))
        assertTrue(isRouted("172.15.255.255"))
        assertTrue(isRouted("172.32.0.0"))
        assertTrue(isRouted("192.167.255.255"))
        assertTrue(isRouted("192.169.0.0"))

        // Private/local IPs must be excluded
        assertFalse(isRouted("10.0.0.1"))
        assertFalse(isRouted("127.0.0.1"))
        assertFalse(isRouted("169.254.1.1"))
        assertFalse(isRouted("172.16.0.1"))
        assertFalse(isRouted("172.31.255.254"))
        assertFalse(isRouted("192.168.1.1"))

        // Exact coverage check: public + excluded == 2^32
        val totalRouted = ranges.sumOf { it.last - it.first + 1 }
        val totalExcluded = excluded.map { Ipv4CidrUtils.cidrToRange(it) }.sumOf { it.last - it.first + 1 }
        assertEquals(1L shl 32, totalRouted + totalExcluded)
    }
}
