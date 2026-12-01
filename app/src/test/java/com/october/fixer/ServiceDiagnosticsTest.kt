package com.october.fixer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceDiagnosticsTest {
    @Test fun sameProcessRestoreRetainsReproductionAndPendingProbes() {
        val focus = DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.PLAYBACK)
        var elapsed = 1000L
        val stats = YoutubeTunnelStats()
        val run = ServiceDiagnosticRun.begin(ServiceDiagnosticRun(focus, { elapsed }) {
            ServiceDiagnosticRun.TunnelStatus(stats, true)
        })
        try {
            assertSame(run, ServiceDiagnosticRun.restore(run.id, focus))
            assertNull(ServiceDiagnosticRun.restore(run.id, DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.FEED)))
            stats.query(YoutubeTunnelStats.Target.VIDEO, YoutubeTunnelStats.Type.A, 2000)
            elapsed = 3500
            assertTrue(run.finish())
            val restored = ServiceDiagnosticRun.restore(run.id, focus)!!
            assertTrue(restored.sampledLines!!.contains("diagnostic.window_s=2"))
            assertTrue(restored.sampledLines!!.contains("tun.youtube.dns.video=a:1/0/0/0 aaaa:0/0/0/0 https:0/0/0/0"))
            restored.collectPlayback()
            assertEquals(listOf("tun.youtube.tcp_state=unavailable"), restored.playbackLines)
            assertNull(restored.outsideProbes)
            assertFalse(restored.finish())
            run.outsideProbes = listOf("probe.state=error")
            assertEquals(run.outsideProbes, restored.outsideProbes)
        } finally {
            ServiceDiagnosticRun.discard(run)
        }
        assertNull(ServiceDiagnosticRun.restore(run.id, focus))
    }

    @Test fun startedAndStoppedTunnelIsASessionChangeEvenWithBothEndpointsOff() {
        val focus = DiagnosticFocus(DiagnosticService.ROBLOX)
        var stats: YoutubeTunnelStats? = null
        val run = ServiceDiagnosticRun(focus, { 1000 }) { ServiceDiagnosticRun.TunnelStatus(stats, false) }
        stats = YoutubeTunnelStats()
        run.finish()
        assertTrue(run.sampledLines!!.contains("diagnostic.tunnel_sample=session_changed"))
        assertFalse(run.sampledLines!!.any { it.startsWith("tun.window.") })
    }

    @Test fun activeTunnelWithMissingStatsDoesNotReportVpnOff() {
        val focus = DiagnosticFocus(DiagnosticService.ROBLOX)
        val run = ServiceDiagnosticRun(focus, { 1000 }) { ServiceDiagnosticRun.TunnelStatus(null, true) }
        run.finish()
        assertEquals(listOf("diagnostic.window_s=0", "diagnostic.tunnel_sample=unavailable"), run.sampledLines)
    }

    @Test fun fixedProbesMatchTheSelectedServiceAndYoutubeSymptom() {
        val feed = DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.FEED).hosts
        val playback = DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.PLAYBACK).hosts
        assertEquals(listOf("www.youtube.com", "youtubei.googleapis.com", "i.ytimg.com"), feed)
        assertEquals(listOf("www.youtube.com", "youtubei.googleapis.com", "redirector.googlevideo.com"), playback)
        assertEquals(playback, DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.FREEZES).hosts)
        assertEquals(feed, DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.PREVIEWS).hosts)
        assertEquals(
            listOf("game.brawlstarsgame.com", "game-assets.brawlstarsgame.com"),
            DiagnosticFocus(DiagnosticService.BRAWL).hosts,
        )
        assertEquals(
            listOf("game.clashroyaleapp.com", "game-assets.clashroyaleapp.com"),
            DiagnosticFocus(DiagnosticService.CLASH).hosts,
        )
        assertTrue(DiagnosticFocus(DiagnosticService.ROBLOX).hosts.all { it.endsWith(".roblox.com") || it.endsWith(".rbxcdn.com") })
        assertTrue(DiagnosticFocus(DiagnosticService.TELEGRAM).hosts.isEmpty())
    }

    @Test fun feedReportsMissingSampleAndDoesNotProbeUnconfirmedWindows() {
        val focus = DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.FEED)
        val stats = YoutubeTunnelStats()
        val run = ServiceDiagnosticRun(focus, { 1000 }) { ServiceDiagnosticRun.TunnelStatus(stats, true) }
        run.finish()
        run.collectFeed(allowProbe = true)
        assertEquals("tun.youtube.api.state=unavailable", run.feedLines.first())
        assertTrue(run.feedLines.contains("tun.youtube.api.sample_error=socket_unavailable"))
        assertTrue(run.feedLines.contains("probe.youtube_api.state=skipped_sample_unavailable"))
        assertTrue(run.playbackLines.isEmpty())
    }

    @Test fun feedReportDistinguishesSkippedAndNonFeedRuns() {
        val focus = DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.FEED)
        val stats = YoutubeTunnelStats()
        val run = ServiceDiagnosticRun(focus, { 1000 }, observeFeed = false) { ServiceDiagnosticRun.TunnelStatus(stats, true) }
        run.finish()
        run.collectFeed(allowProbe = false)
        assertEquals("tun.youtube.api.state=skipped", run.feedLines.first())
        assertTrue(run.feedLines.contains("probe.youtube_api.state=skipped"))
        val other = ServiceDiagnosticRun(DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.PLAYBACK), { 1000 }) {
            ServiceDiagnosticRun.TunnelStatus(stats, true)
        }
        other.finish()
        other.collectFeed(allowProbe = true)
        assertTrue(other.feedLines.isEmpty())
    }

    @Test fun quickReportDoesNotCollectPlaybackCountersForVideoSymptom() {
        val focus = DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.FREEZES)
        val run = ServiceDiagnosticRun(focus, { 1000 }, observePlayback = false) {
            ServiceDiagnosticRun.TunnelStatus(YoutubeTunnelStats(), true)
        }
        run.finish()
        run.collectPlayback()
        assertTrue(run.playbackLines.isEmpty())
    }

    @Test fun historyIncludesOnlyTheSelectedServiceAndVpnEvents() {
        val youtube = DiagnosticFocus(DiagnosticService.YOUTUBE, YoutubeSymptom.FEED)
        assertTrue(youtube.includesEvent("vpn_running"))
        assertTrue(youtube.includesEvent("network_changed"))
        assertFalse(youtube.includesEvent("clash_assets_relay"))
        assertFalse(youtube.includesEvent("telegram_start"))
        assertFalse(youtube.includesEvent("telegram_relay"))
        assertFalse(youtube.includesEvent("probe"))
        assertTrue(DiagnosticFocus(DiagnosticService.CLASH).includesEvent("clash_assets_relay"))
        assertTrue(DiagnosticFocus(DiagnosticService.TELEGRAM).includesEvent("telegram_relay"))
    }

    @Test fun upstreamRowsAreScopedAndShowOnlyNewAttempts() {
        DnsStats.reset()
        try {
            DnsStats.hit("youtube_video", "cache", "ok", 0)
            val before = DnsStats.snapshot("youtube_")
            DnsStats.hit("youtube_api", "doh_g1", "timeout", 1500)
            DnsStats.hit("youtube_video", "cache", "ok", 0)
            DnsStats.hit("rbx_tr", "doh_g1", "ok", 40)
            assertEquals(
                listOf("dns.youtube_api.doh_g1.timeout=1/avg1500", "dns.youtube_video.cache.ok=1/avg0"),
                DnsStats.dnsLines(DnsStats.snapshot("youtube_"), before),
            )
        } finally {
            DnsStats.reset()
        }
    }
}
