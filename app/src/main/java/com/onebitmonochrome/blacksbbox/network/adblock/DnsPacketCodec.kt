package com.onebitmonochrome.blacksbbox.network.adblock

import java.util.Locale

internal data class DnsUdpQuery(
    val sourceAddress: ByteArray,
    val dnsServerAddress: ByteArray,
    val sourcePort: Int,
    val dnsMessage: ByteArray,
    val questionName: String?,
    val questionEnd: Int,
    val ipIdentification: Int,
    val ipTos: Int
)

/** Small IPv4/UDP DNS codec for the DNS-only TUN route. */
internal object DnsPacketCodec {
    private const val IPV4_HEADER_BYTES = 20
    private const val UDP_HEADER_BYTES = 8
    private const val DNS_HEADER_BYTES = 12
    private const val DNS_PORT = 53
    private const val MAX_DNS_MESSAGE_BYTES = 65_507

    fun isPacketForAddress(packet: ByteArray, expectedAddress: ByteArray): Boolean =
        expectedAddress.size == 4 &&
            packet.size >= IPV4_HEADER_BYTES &&
            ((packet[0].toInt() and 0xff) ushr 4) == 4 &&
            packet.copyOfRange(16, 20).contentEquals(expectedAddress)

    fun parseIpv4UdpQuery(packet: ByteArray, expectedDnsAddress: ByteArray): DnsUdpQuery? {
        if (packet.size < IPV4_HEADER_BYTES + UDP_HEADER_BYTES + DNS_HEADER_BYTES) return null
        if (expectedDnsAddress.size != 4 || ((packet[0].toInt() and 0xff) ushr 4) != 4) return null

        val ipHeaderBytes = (packet[0].toInt() and 0x0f) * 4
        if (ipHeaderBytes < IPV4_HEADER_BYTES || packet.size < ipHeaderBytes + UDP_HEADER_BYTES) return null

        val ipTotalBytes = readU16(packet, 2)
        if (ipTotalBytes < ipHeaderBytes + UDP_HEADER_BYTES + DNS_HEADER_BYTES || ipTotalBytes > packet.size) {
            return null
        }

        // Fragmented requests need reassembly; ignore them rather than parsing a partial DNS message.
        val fragmentFlagsAndOffset = readU16(packet, 6)
        if ((fragmentFlagsAndOffset and 0x3fff) != 0) return null
        if ((packet[9].toInt() and 0xff) != 17) return null

        val destinationAddress = packet.copyOfRange(16, 20)
        if (!destinationAddress.contentEquals(expectedDnsAddress)) return null

        val udpOffset = ipHeaderBytes
        val sourcePort = readU16(packet, udpOffset)
        val destinationPort = readU16(packet, udpOffset + 2)
        if (destinationPort != DNS_PORT) return null

        val udpBytes = readU16(packet, udpOffset + 4)
        if (udpBytes < UDP_HEADER_BYTES + DNS_HEADER_BYTES || udpOffset + udpBytes > ipTotalBytes) return null

        val dnsMessage = packet.copyOfRange(udpOffset + UDP_HEADER_BYTES, udpOffset + udpBytes)
        val question = parseQuestion(dnsMessage) ?: return null
        val flags = readU16(dnsMessage, 2)
        if ((flags and 0x8000) != 0) return null // Responses are never treated as requests.

        return DnsUdpQuery(
            sourceAddress = packet.copyOfRange(12, 16),
            dnsServerAddress = destinationAddress,
            sourcePort = sourcePort,
            dnsMessage = dnsMessage,
            questionName = question.name?.lowercase(Locale.ROOT),
            questionEnd = question.endOffset,
            ipIdentification = readU16(packet, 4),
            ipTos = packet[1].toInt() and 0xff
        )
    }

    fun blockedResponse(query: DnsUdpQuery): ByteArray = responseWithRcode(query, rcode = 3)

    fun serverFailureResponse(query: DnsUdpQuery): ByteArray = responseWithRcode(query, rcode = 2)

    fun normalizeResponseId(query: DnsUdpQuery, response: ByteArray, rcode: Int? = null): ByteArray? {
        if (response.size < DNS_HEADER_BYTES || (readU16(response, 2) and 0x8000) == 0) return null
        if (rcode != null && rcode !in 0..15) return null
        return response.copyOf().also {
            writeU16(it, 0, readU16(query.dnsMessage, 0))
            if (rcode != null) {
                writeU16(it, 2, (readU16(it, 2) and 0xfff0) or rcode)
            }
        }
    }

    /** Wraps a DNS message in IPv4/UDP packets and fragments it to the supplied TUN MTU. */
    fun buildIpv4UdpResponse(
        query: DnsUdpQuery,
        dnsMessage: ByteArray,
        mtu: Int = 1500
    ): List<ByteArray>? {
        if (query.sourceAddress.size != 4 || query.dnsServerAddress.size != 4) return null
        if (dnsMessage.size < DNS_HEADER_BYTES || dnsMessage.size > MAX_DNS_MESSAGE_BYTES) return null
        if (mtu < IPV4_HEADER_BYTES + UDP_HEADER_BYTES) return null

        val udpBytes = UDP_HEADER_BYTES + dnsMessage.size
        val udpDatagram = ByteArray(udpBytes)
        writeU16(udpDatagram, 0, DNS_PORT)
        writeU16(udpDatagram, 2, query.sourcePort)
        writeU16(udpDatagram, 4, udpBytes)
        // A zero UDP checksum is valid for IPv4.
        dnsMessage.copyInto(udpDatagram, UDP_HEADER_BYTES)

        val maxFragmentPayload = ((mtu - IPV4_HEADER_BYTES) / 8) * 8
        if (maxFragmentPayload <= 0) return null

        val packets = ArrayList<ByteArray>()
        var offset = 0
        while (offset < udpDatagram.size) {
            val remaining = udpDatagram.size - offset
            val fragmentBytes = minOf(remaining, maxFragmentPayload)
            val hasMore = fragmentBytes < remaining
            if (hasMore && fragmentBytes % 8 != 0) return null

            val packet = ByteArray(IPV4_HEADER_BYTES + fragmentBytes)
            packet[0] = 0x45
            packet[1] = query.ipTos.toByte()
            writeU16(packet, 2, packet.size)
            writeU16(packet, 4, query.ipIdentification)
            val fragmentOffset = (offset / 8) or if (hasMore) 0x2000 else 0
            writeU16(packet, 6, fragmentOffset)
            packet[8] = 64
            packet[9] = 17
            query.dnsServerAddress.copyInto(packet, 12)
            query.sourceAddress.copyInto(packet, 16)
            udpDatagram.copyInto(packet, IPV4_HEADER_BYTES, offset, offset + fragmentBytes)
            writeU16(packet, 10, internetChecksum(packet, 0, IPV4_HEADER_BYTES))
            packets += packet
            offset += fragmentBytes
        }
        return packets
    }

    internal fun internetChecksum(bytes: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var index = offset
        val end = offset + length
        while (index + 1 < end) {
            sum += ((bytes[index].toInt() and 0xff) shl 8) or (bytes[index + 1].toInt() and 0xff)
            index += 2
        }
        if (index < end) sum += (bytes[index].toInt() and 0xff) shl 8
        while ((sum ushr 16) != 0L) sum = (sum and 0xffff) + (sum ushr 16)
        return sum.inv().toInt() and 0xffff
    }

    private data class ParsedQuestion(val name: String?, val endOffset: Int)

    private data class ParsedName(val name: String?, val endOffset: Int)

    private fun parseQuestion(message: ByteArray): ParsedQuestion? {
        if (message.size < DNS_HEADER_BYTES || readU16(message, 4) != 1) return null
        val parsedName = readName(message, DNS_HEADER_BYTES) ?: return null
        val end = parsedName.endOffset + 4 // QTYPE and QCLASS
        if (end > message.size) return null
        return ParsedQuestion(parsedName.name, end)
    }

    /** Reads a DNS name, including compression pointers, without following a pointer loop. */
    private fun readName(message: ByteArray, start: Int): ParsedName? {
        var cursor = start
        var consumedEnd = -1
        var wireLength = 1 // The terminating root label.
        var canFilter = true
        val labels = ArrayList<String>()
        val visitedPointers = HashSet<Int>()
        repeat(128) {
            if (cursor >= message.size) return null
            val length = message[cursor].toInt() and 0xff
            when {
                length == 0 -> {
                    if (consumedEnd == -1) consumedEnd = cursor + 1
                    return ParsedName(if (canFilter) labels.joinToString(".") else null, consumedEnd)
                }
                (length and 0xc0) == 0xc0 -> {
                    if (cursor + 1 >= message.size) return null
                    val pointer = ((length and 0x3f) shl 8) or (message[cursor + 1].toInt() and 0xff)
                    if (pointer < DNS_HEADER_BYTES || pointer >= cursor || !visitedPointers.add(pointer)) return null
                    if (consumedEnd == -1) consumedEnd = cursor + 2
                    cursor = pointer
                }
                (length and 0xc0) != 0 || length > 63 -> return null
                else -> {
                    if (cursor + 1 + length > message.size) return null
                    wireLength += length + 1
                    if (wireLength > 255) return null
                    val chars = CharArray(length)
                    for (index in 0 until length) {
                        val value = message[cursor + 1 + index].toInt() and 0xff
                        // Unsupported label bytes remain forwardable but are never blocklisted.
                        if (value !in 0x21..0x7e || value == '.'.code) {
                            canFilter = false
                        }
                        chars[index] = if (value in 0x21..0x7e && value != '.'.code) value.toChar() else '?'
                    }
                    val label = String(chars)
                    labels += label
                    cursor += length + 1
                }
            }
        }
        return null
    }

    private fun responseWithRcode(query: DnsUdpQuery, rcode: Int): ByteArray {
        val response = query.dnsMessage.copyOf(query.questionEnd)
        val queryFlags = readU16(response, 2)
        val responseFlags = 0x8000 or (queryFlags and 0x7910) or 0x0080 or rcode
        writeU16(response, 2, responseFlags)
        writeU16(response, 4, 1) // One question.
        writeU16(response, 6, 0) // No answers.
        writeU16(response, 8, 0) // No authority records.
        writeU16(response, 10, 0) // Drop an optional EDNS record from the request.
        return response
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private fun writeU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 8).toByte()
        bytes[offset + 1] = value.toByte()
    }
}
