package com.example.socks5vpn.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class DnsProcessorTest {
    @Test
    fun cacheKeyIgnoresDomainCase() {
        assertEquals(
            DnsProcessor.cacheKey("WWW.Google.COM", 1),
            DnsProcessor.cacheKey("www.google.com", 1)
        )
    }

    @Test
    fun positiveResponseUsesShortestAnswerTtlAndAgesCachedTtls() {
        val response = dnsResponse(
            responseCode = 0,
            answers = listOf(
                record(5, 300, byteArrayOf(0xC0.toByte(), 0x0C)),
                record(1, 120, byteArrayOf(1, 2, 3, 4))
            ),
            additional = listOf(record(41, 0x00008000, byteArrayOf()))
        )

        val metadata = DnsProcessor.parseCacheMetadata(response)!!
        assertEquals(120L, metadata.lifetimeSeconds)
        assertEquals(2, metadata.ttlOffsets.size)

        val aged = DnsProcessor.responseWithElapsedTtl(response, metadata.ttlOffsets, 7)
        assertArrayEquals(longBytes(293), aged.copyOfRange(metadata.ttlOffsets[0], metadata.ttlOffsets[0] + 4))
        assertArrayEquals(longBytes(113), aged.copyOfRange(metadata.ttlOffsets[1], metadata.ttlOffsets[1] + 4))
    }

    @Test
    fun negativeResponseUsesSmallerOfSoaTtlAndMinimum() {
        val soaData = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeShort(0xC00C)
                out.writeShort(0xC00C)
                out.writeInt(1)
                out.writeInt(2)
                out.writeInt(3)
                out.writeInt(4)
                out.writeInt(60)
            }
        }.toByteArray()
        val response = dnsResponse(
            responseCode = 3,
            authority = listOf(record(6, 600, soaData))
        )

        assertEquals(60L, DnsProcessor.parseCacheMetadata(response)?.lifetimeSeconds)
    }

    @Test
    fun cnameOnlyNoDataResponseUsesSoaNegativeTtl() {
        val soaData = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeShort(0xC00C)
                out.writeShort(0xC00C)
                repeat(4) { out.writeInt(it + 1) }
                out.writeInt(45)
            }
        }.toByteArray()
        val response = dnsResponse(
            responseCode = 0,
            answers = listOf(record(5, 300, byteArrayOf(0xC0.toByte(), 0x0C))),
            authority = listOf(record(6, 600, soaData))
        )

        assertEquals(45L, DnsProcessor.parseCacheMetadata(response)?.lifetimeSeconds)
    }

    @Test
    fun zeroTtlAndServerFailureAreNotCached() {
        assertNull(
            DnsProcessor.parseCacheMetadata(
                dnsResponse(responseCode = 0, answers = listOf(record(1, 0, byteArrayOf(1, 2, 3, 4))))
            )
        )
        assertNull(DnsProcessor.parseCacheMetadata(dnsResponse(responseCode = 2)))
    }

    private fun dnsResponse(
        responseCode: Int,
        answers: List<ByteArray> = emptyList(),
        authority: List<ByteArray> = emptyList(),
        additional: List<ByteArray> = emptyList()
    ): ByteArray {
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeShort(0x1234)
                out.writeShort(0x8180 or responseCode)
                out.writeShort(1)
                out.writeShort(answers.size)
                out.writeShort(authority.size)
                out.writeShort(additional.size)
                out.write(byteArrayOf(7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(), 3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0))
                out.writeShort(1)
                out.writeShort(1)
                (answers + authority + additional).forEach(out::write)
            }
        }.toByteArray()
    }

    private fun record(type: Int, ttl: Int, data: ByteArray): ByteArray {
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeShort(0xC00C)
                out.writeShort(type)
                out.writeShort(1)
                out.writeInt(ttl)
                out.writeShort(data.size)
                out.write(data)
            }
        }.toByteArray()
    }

    private fun longBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )
}
