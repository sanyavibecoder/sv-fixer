package com.october.fixer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubePlaybackSocketTest {
    @Test fun reportsConnectSourcesAndZeroActivityBetweenSeconds() {
        val result = decode(4500, 1, 2, 1, 0, 1, 825, 0, 4201, 500, 0, 0, 300, 50)
        assertEquals(
            listOf(
                "tun.youtube.tcp_state=mixed",
                "tun.youtube.tcp_ok=sni:2 dns:1",
                "tun.youtube.tcp_failed=sni:0 dns:1",
                "tun.youtube.tcp_existing=1",
                "tun.youtube.rx_window_ms=4500",
                "tun.youtube.rx_bytes=825",
                "tun.youtube.rx_last_ms=4200",
                "tun.youtube.rx_bps.0=500,0,0,300,50",
            ), result,
        )
    }

    @Test fun noNewConnectionDistinguishesExistingTrafficFromUnknown() {
        val unknown = decode(2000, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals("tun.youtube.tcp_state=unknown", unknown.first())
        assertTrue(unknown.contains("tun.youtube.rx_last_ms=none"))
        assertEquals("tun.youtube.tcp_state=existing", decode(1000, 0, 0, 0, 0, 1, 12, 0, 800, 12).first())
        assertEquals("tun.youtube.tcp_state=failed", decode(1000, 0, 0, 1, 0, 0, 0, 0, 0, 0).first())
    }

    @Test fun longWindowKeepsOnlyTheLatestSixtySecondsAndValidReportLines() {
        val result = decode(90000, 0, 1, 0, 0, 0, 60, 30, 101, *LongArray(60))
        assertTrue(result.contains("tun.youtube.rx_bps.30=0,0,0,0,0,0,0,0"))
        assertTrue(result.contains("tun.youtube.rx_bps.86=0,0,0,0"))
        assertTrue(result.contains("tun.youtube.rx_last_ms=100"))
        assertTrue(result.all { ReportFormat.LINE.matches(it) })
    }

    @Test fun rejectsIncompleteRepliesAndRepliesFromAnEarlierRun() {
        val sample = packet(1, 1000, 0, 0, 0, 0, 0, 100, 0, 500, 100)
        assertNull(YoutubePlaybackSocket.decode(1, sample, sample.size - 8))
        assertNull(YoutubePlaybackSocket.decode(2, sample, sample.size))
    }

    @Test fun feedMeasurementShowsDistinctConnectionStages() {
        val bytes = packet(7, 4200, 5, 1, 4, 3, 1, 1, 2, 908)
        val sample = YoutubePlaybackSocket.decodeFeed(7, bytes, bytes.size)!!
        assertEquals(listOf(
            "tun.youtube.api.state=observed",
            "tun.youtube.api.window_ms=4200",
            "tun.youtube.api.connections=5",
            "tun.youtube.api.existing=1",
            "tun.youtube.api.tcp_connected=4",
            "tun.youtube.api.rx_connections=3",
            "tun.youtube.api.tls_server_hello=1",
            "tun.youtube.api.tls_alert=1",
            "tun.youtube.api.zero_rx_closed=2",
            "tun.youtube.api.rx_bytes=908",
        ), sample.lines())
        assertTrue(sample.lines().all { ReportFormat.LINE.matches(it) })
    }

    @Test fun feedMeasurementDistinguishesZeroesFromMissingOrStaleReplies() {
        val unanswered = packet(7, 4200, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals("no_matched_traffic", YoutubePlaybackSocket.decodeFeed(7, unanswered, unanswered.size)?.state)
        assertNull(YoutubePlaybackSocket.decodeFeed(8, unanswered, unanswered.size))
        assertNull(YoutubePlaybackSocket.decodeFeed(7, unanswered, unanswered.size - 8))
        val impossible = packet(7, 4200, 1, 0, 1, 1, 1, 1, 0, 300)
        assertNull(YoutubePlaybackSocket.decodeFeed(7, impossible, impossible.size))
    }

    private fun decode(vararg values: Long): List<String> {
        val sample = packet(1, *values)
        return YoutubePlaybackSocket.decode(1, sample, sample.size)!!
    }

    private fun packet(vararg values: Long): ByteArray =
        ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN).apply {
            values.forEach { putLong(it) }
        }.array()
}
