package com.onebitmonochrome.blacksbbox.network.adblock

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsPacketCodecTest {
    private val dnsGateway = byteArrayOf(10, 77, 0, 2)

    @Test
    fun parsesDnsUdpQueryAndBuildsNxDomainResponse() {
        val packet = ipv4DnsQuery("ads.doubleclick.net")
        val query = DnsPacketCodec.parseIpv4UdpQuery(packet, dnsGateway)

        assertNotNull(query)
        assertEquals("ads.doubleclick.net", query!!.questionName)
        assertEquals(53_000, query.sourcePort)

        val response = DnsPacketCodec.blockedResponse(query)
        assertEquals(0x1234, readU16(response, 0))
        assertEquals(3, readU16(response, 2) and 0x000f)
        assertEquals(1, readU16(response, 4))
        assertEquals(0, readU16(response, 6))
        assertEquals(query.questionEnd, response.size)
    }

    @Test
    fun rejectsFragmentsWrongProtocolAndInvalidUdpLength() {
        val fragmented = ipv4DnsQuery("example.org").apply { this[6] = 0x20 }
        val wrongProtocol = ipv4DnsQuery("example.org").apply { this[9] = 6 }
        val invalidUdpLength = ipv4DnsQuery("example.org").apply {
            this[24] = 0
            this[25] = 1
        }

        assertNull(DnsPacketCodec.parseIpv4UdpQuery(fragmented, dnsGateway))
        assertNull(DnsPacketCodec.parseIpv4UdpQuery(wrongProtocol, dnsGateway))
        assertNull(DnsPacketCodec.parseIpv4UdpQuery(invalidUdpLength, dnsGateway))
    }

    @Test
    fun unsupportedLabelBytesAreForwardableButNotFilterable() {
        val query = DnsPacketCodec.parseIpv4UdpQuery(
            ipv4DnsQuery(byteArrayOf(3, 0x61, 0xe9.toByte(), 0x62, 7) + "example".encodeToByteArray() +
                byteArrayOf(0, 0, 1, 0, 1)),
            dnsGateway
        )

        assertNotNull(query)
        assertNull(query!!.questionName)
    }

    @Test
    fun restoresTheOriginalQueryIdOnUpstreamResponses() {
        val query = DnsPacketCodec.parseIpv4UdpQuery(ipv4DnsQuery("example.org"), dnsGateway)!!
        val upstream = ByteArray(12).apply {
            this[0] = 0x55
            this[1] = 0x66
            this[2] = 0x80.toByte()
        }

        val normalized = DnsPacketCodec.normalizeResponseId(query, upstream)
        assertNotNull(normalized)
        assertEquals(0x1234, readU16(normalized!!, 0))
        assertNull(DnsPacketCodec.normalizeResponseId(query, ByteArray(11)))
        assertNull(DnsPacketCodec.normalizeResponseId(query, ByteArray(12)))
    }

    @Test
    fun fragmentsLargeDnsResponsesWithValidIpv4Headers() {
        val query = DnsPacketCodec.parseIpv4UdpQuery(ipv4DnsQuery("example.org"), dnsGateway)!!
        val dnsResponse = ByteArray(130).apply { this[2] = 0x80.toByte() }

        val fragments = DnsPacketCodec.buildIpv4UdpResponse(query, dnsResponse, mtu = 60)
        assertNotNull(fragments)
        assertTrue(fragments!!.size > 1)

        var expectedOffset = 0
        fragments.forEachIndexed { index, fragment ->
            assertTrue(fragment.size <= 60)
            assertEquals(0, DnsPacketCodec.internetChecksum(fragment, 0, 20))
            assertEquals(expectedOffset / 8, readU16(fragment, 6) and 0x1fff)
            expectedOffset += fragment.size - 20
            val hasMoreFragments = (readU16(fragment, 6) and 0x2000) != 0
            assertEquals(index != fragments.lastIndex, hasMoreFragments)
        }
        assertEquals(8 + dnsResponse.size, expectedOffset)
    }

    @Test
    fun recognizesPacketsForTheSyntheticDnsAddress() {
        assertTrue(DnsPacketCodec.isPacketForAddress(ipv4DnsQuery("example.org"), dnsGateway))
        assertFalse(DnsPacketCodec.isPacketForAddress(ipv4DnsQuery("example.org"), byteArrayOf(10, 0, 0, 1)))
    }

    private fun ipv4DnsQuery(host: String): ByteArray {
        val questionName = ByteArrayOutputStream()
        host.split('.').forEach { label ->
            val encodedLabel = label.encodeToByteArray()
            questionName.write(encodedLabel.size)
            questionName.write(encodedLabel)
        }
        questionName.write(0)
        return ipv4DnsQuery(questionName.toByteArray())
    }

    private fun ipv4DnsQuery(questionName: ByteArray): ByteArray {
        val dnsMessage = ByteArray(12 + questionName.size + 4).apply {
            this[0] = 0x12
            this[1] = 0x34
            this[2] = 0x01
            this[5] = 0x01
            questionName.copyInto(this, 12)
            val questionEnd = 12 + questionName.size
            this[questionEnd + 1] = 0x01 // QTYPE A
            this[questionEnd + 3] = 0x01 // QCLASS IN
        }
        val udpLength = 8 + dnsMessage.size
        return ByteArray(20 + udpLength).apply {
            this[0] = 0x45
            writeU16(this, 2, size)
            writeU16(this, 4, 0x3344)
            writeU16(this, 6, 0x4000)
            this[8] = 64
            this[9] = 17
            byteArrayOf(192.toByte(), 0, 2, 20).copyInto(this, 12)
            dnsGateway.copyInto(this, 16)
            writeU16(this, 20, 53_000)
            writeU16(this, 22, 53)
            writeU16(this, 24, udpLength)
            dnsMessage.copyInto(this, 28)
        }
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private fun writeU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 8).toByte()
        bytes[offset + 1] = value.toByte()
    }
}
