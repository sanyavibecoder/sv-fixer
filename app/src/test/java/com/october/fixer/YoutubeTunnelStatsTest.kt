package com.october.fixer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeTunnelStatsTest {
    @Test fun classifiesOnlyYouTubeHostGroups() {
        assertEquals(YoutubeTunnelStats.Target.API, YoutubeTunnelStats.target("youtubei.youtube.com"))
        assertEquals(YoutubeTunnelStats.Target.API, YoutubeTunnelStats.target("youtube.googleapis.com"))
        assertEquals(YoutubeTunnelStats.Target.VIDEO, YoutubeTunnelStats.target("rr1---example.googlevideo.com"))
        assertEquals(YoutubeTunnelStats.Target.IMAGES, YoutubeTunnelStats.target("yt3.ggpht.com"))
        assertEquals(YoutubeTunnelStats.Target.WEB, YoutubeTunnelStats.target("youtu.be"))
        listOf("notgooglevideo.com", "youtubei.googleapis.com.example.org", "www.googleapis.com", "photos.ggpht.com")
            .forEach { assertNull(YoutubeTunnelStats.target(it)) }
    }

    @Test fun reportSeparatesQueriesFromWrittenRepliesAndKeepsOnlyFixedFields() {
        val stats = YoutubeTunnelStats()
        val api = YoutubeTunnelStats.Target.API
        val video = YoutubeTunnelStats.Target.VIDEO
        val a = YoutubeTunnelStats.Type.A
        val aaaa = YoutubeTunnelStats.Type.AAAA
        val https = YoutubeTunnelStats.Type.HTTPS
        stats.query(api, a, 2000)
        stats.reply(api, a, 0, 1)
        stats.query(api, https, 3000) // Still waiting for a reply.
        stats.query(video, a, 5000)
        stats.reply(video, a, 3, 0)
        stats.query(video, aaaa, 4000) // A slower worker observed an earlier query.
        stats.reply(video, aaaa, 0, 0)
        stats.dropYoutubeUdp443(6200)
        val report = stats.lines(now = 8500, running = true)
        assertTrue(report.contains("tun.youtube.session=current"))
        assertTrue(report.contains("tun.youtube.dns.api=a:1/1/0/0 aaaa:0/0/0/0 https:1/0/0/0"))
        assertTrue(report.contains("tun.youtube.dns.video=a:1/0/0/1 aaaa:1/0/1/0 https:0/0/0/0"))
        assertTrue(report.contains("tun.youtube.dns_age_s=3"))
        assertTrue(report.contains("tun.youtube.udp443_drop=1"))
        assertTrue(report.contains("tun.youtube.udp443_drop_age_s=2"))
        assertTrue(report.all { ReportFormat.LINE.matches(it) })
        assertFalse(report.any { "googlevideo.com" in it })
    }

    @Test fun freshSessionHasNoActivityAndStoppedSessionIsMarked() {
        val stats = YoutubeTunnelStats()
        assertTrue(stats.lines(now = 0, running = true).contains("tun.youtube.dns_age_s=none"))
        assertTrue(stats.lines(now = 0, running = true).contains("tun.youtube.udp443_drop=0"))
        assertTrue(stats.lines(now = 0, running = false).contains("tun.youtube.session=last"))
    }

    @Test fun measurementDeltasExcludeEarlierTraffic() {
        val stats = YoutubeTunnelStats()
        val api = YoutubeTunnelStats.Target.API
        val video = YoutubeTunnelStats.Target.VIDEO
        val a = YoutubeTunnelStats.Type.A
        stats.query(api, a, 1000)
        stats.reply(api, a, 0, 1)
        stats.dropYoutubeUdp443(1100)
        val before = stats.snapshot()
        val idle = stats.snapshot().lines(3000, before)
        assertTrue(idle.contains("tun.youtube.dns_age_s=none"))
        stats.query(video, a, 3500)
        stats.reply(video, a, 2, 0)
        val report = stats.snapshot().lines(5000, before)
        assertTrue(report.contains("tun.youtube.dns.api=a:0/0/0/0 aaaa:0/0/0/0 https:0/0/0/0"))
        assertTrue(report.contains("tun.youtube.dns.video=a:1/0/0/1 aaaa:0/0/0/0 https:0/0/0/0"))
        assertTrue(report.contains("tun.youtube.dns_age_s=1"))
        assertTrue(report.contains("tun.youtube.udp443_drop=0"))
        assertTrue(report.contains("tun.youtube.udp443_drop_age_s=none"))
    }
}
