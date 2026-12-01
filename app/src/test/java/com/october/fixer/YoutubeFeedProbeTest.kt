package com.october.fixer

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeFeedProbeTest {
    @Test fun readOnlyValidBoundedHttpStatusLine() {
        val response = "HTTP/1.1 404 Not Found\r\nHeader: value\r\n".byteInputStream()
        assertEquals(404, YoutubeFeedProbe.readHttpStatus(response))
        assertEquals('H'.code, response.read())
        assertEquals(403, YoutubeFeedProbe.readHttpStatus("HTTP/1.0 403\r\n".byteInputStream()))
        assertNull(YoutubeFeedProbe.readHttpStatus("HTTP/1.1 600 Invalid\r\n".byteInputStream()))
        assertNull(YoutubeFeedProbe.readHttpStatus("HTTP/1.1 200 OK\n".byteInputStream()))
        assertNull(YoutubeFeedProbe.readHttpStatus(("HTTP/1.1 200 " + "a".repeat(256)).byteInputStream()))
    }

    @Test fun socksStatusIncludesRemoteRejectionAndSkipsAddressExactly() {
        val response = DataInputStream(ByteArrayInputStream(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0, 23)))
        assertEquals(5, YoutubeFeedProbe.readSocksReply(response))
        assertEquals(23, response.readUnsignedByte())
        val malformed = DataInputStream(ByteArrayInputStream(byteArrayOf(5, 0, 1, 1, 0, 0, 0, 0, 0, 0)))
        assertNull(YoutubeFeedProbe.readSocksReply(malformed))
    }

    @Test fun probeReportsHttpAsSeparateSyntheticEvidence() {
        val result = YoutubeFeedProbe.Result(YoutubeFeedProbe.State.RESPONSE, YoutubeFeedProbe.Stage.HTTP, httpCode = 404)
        assertTrue(result.lines().contains("probe.youtube_api.scope=sv_fixer_proxy"))
        assertTrue(result.lines().contains("probe.youtube_api.http=404"))
        assertTrue(result.lines().all { ReportFormat.LINE.matches(it) })
    }

    @Test fun onlyRecentUsableTunnelIpv4IsAvailableForTheProbe() {
        val network = DnsNetwork(null)
        val address = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val query = DnsPolicy.addressQuery(YoutubeFeedProbe.HOST)
        rememberReply(network, query, lookupStarted = 1000, addresses = listOf(loopback, address))
        assertEquals(address, network.recentYoutubeApiAddress(60_999))
        assertNull(network.recentYoutubeApiAddress(61_000))
        rememberReply(network, query, lookupStarted = 5000, addresses = listOf(loopback))
        assertNull(network.recentYoutubeApiAddress(6000))
    }

    @Test fun cachedTunnelDnsReplyKeepsOriginalExpiry() {
        val network = DnsNetwork(null)
        val query = DnsPolicy.addressQuery(YoutubeFeedProbe.HOST)
        val address = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        rememberReply(network, query, lookupStarted = 1000, addresses = listOf(address))
        rememberReply(network, query, lookupStarted = 56_000, addresses = listOf(address), fromCache = true)
        assertEquals(address, network.recentYoutubeApiAddress(60_999))
        assertNull(network.recentYoutubeApiAddress(61_000))
    }

    @Test fun feedProbeHonorsShortAndZeroTtlWithoutChangingTheDnsCacheFloor() {
        val network = DnsNetwork(null)
        val query = DnsPolicy.addressQuery(YoutubeFeedProbe.HOST)
        val address = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val short = rememberReply(network, query, lookupStarted = 1000, addresses = listOf(address), ttlSeconds = 5)
        assertEquals(address, network.recentYoutubeApiAddress(5999))
        assertNull(network.recentYoutubeApiAddress(6000))
        assertEquals(30_000L, PacketUtils.cacheTtlMs(short))
        val zero = rememberReply(network, query, lookupStarted = 7000, addresses = listOf(address), ttlSeconds = 0)
        assertNull(network.recentYoutubeApiAddress(7000))
        assertEquals(30_000L, PacketUtils.cacheTtlMs(zero))
    }

    @Test fun activePhysicalNetworkCannotUseAPreviousGenerationsLateDnsReply() {
        val previous = DnsNetwork(null)
        var active = previous
        val stats = YoutubeTunnelStats(dnsNetwork = { active })
        val previousAddress = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
        val currentAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val query = DnsPolicy.addressQuery(YoutubeFeedProbe.HOST)
        rememberReply(previous, query, lookupStarted = 1000, addresses = listOf(previousAddress))
        active = DnsNetwork(null)
        assertNull(stats.dnsNetwork()?.recentYoutubeApiAddress(2000))
        rememberReply(active, query, lookupStarted = 2100, addresses = listOf(currentAddress))
        rememberReply(previous, query, lookupStarted = 2200, addresses = listOf(previousAddress))
        assertEquals(currentAddress, stats.dnsNetwork()?.recentYoutubeApiAddress(2300))
    }

    private fun rememberReply(
        network: DnsNetwork,
        query: ByteArray,
        lookupStarted: Long,
        addresses: List<InetAddress>,
        fromCache: Boolean = false,
        ttlSeconds: Int = 60,
    ): ByteArray {
        val headerAndQuestion = query.copyOf().apply {
            this[2] = 0x81.toByte()
            this[3] = 0x80.toByte()
            this[7] = addresses.size.toByte()
        }
        val answers = addresses.flatMap {
            (byteArrayOf(0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, ttlSeconds.toByte(), 0, 4) + it.address).toList()
        }
        return (headerAndQuestion + answers.toByteArray()).also {
            network.rememberYoutubeApiReply(query, it, lookupStarted, fromCache)
        }
    }
}
