package com.october.fixer

import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.Future

internal enum class DiagnosticService(val key: String, val title: Int, val dnsPrefix: String?) {
    YOUTUBE("youtube", R.string.diagnostic_youtube, "youtube_"),
    ROBLOX("roblox", R.string.diagnostic_roblox, "rbx_"),
    BRAWL("brawl", R.string.diagnostic_brawl, "brawl."),
    CLASH("clash", R.string.diagnostic_clash, "clash."),
    TELEGRAM("telegram", R.string.diagnostic_telegram, null),
    OTHER("other", R.string.help_other_service, null),
}

internal enum class YoutubeSymptom(val key: String, val title: Int, val video: Boolean = false) {
    APP("app", R.string.diagnostic_youtube_app),
    FEED("feed", R.string.diagnostic_youtube_feed),
    PREVIEWS("previews", R.string.diagnostic_youtube_previews),
    PLAYBACK("playback", R.string.diagnostic_youtube_playback, video = true),
    FREEZES("freezes", R.string.diagnostic_youtube_freezes, video = true),
    OTHER("other", R.string.diagnostic_youtube_other),
}

internal data class DiagnosticFocus(val service: DiagnosticService, val symptom: YoutubeSymptom? = null) {
    val hosts: List<String>
        get() = when (service) {
            DiagnosticService.YOUTUBE -> when (symptom) {
                YoutubeSymptom.APP, YoutubeSymptom.FEED, YoutubeSymptom.PREVIEWS ->
                    listOf("www.youtube.com", "youtubei.googleapis.com", "i.ytimg.com")
                YoutubeSymptom.PLAYBACK, YoutubeSymptom.FREEZES ->
                    listOf("www.youtube.com", "youtubei.googleapis.com", "redirector.googlevideo.com")
                else -> listOf("www.youtube.com", "youtubei.googleapis.com", "i.ytimg.com", "redirector.googlevideo.com")
            }
            DiagnosticService.ROBLOX -> listOf(
                "www.roblox.com", "tr.rbxcdn.com", "t0.rbxcdn.com", "c0.rbxcdn.com", "thumbnails.roblox.com",
            )
            DiagnosticService.BRAWL -> listOf("game.brawlstarsgame.com", "game-assets.brawlstarsgame.com")
            DiagnosticService.CLASH -> listOf("game.clashroyaleapp.com", "game-assets.clashroyaleapp.com")
            DiagnosticService.TELEGRAM, DiagnosticService.OTHER -> emptyList()
        }

    fun includesEvent(stage: String): Boolean = when (stage) {
        "telegram_start", "telegram_relay" -> service == DiagnosticService.TELEGRAM
        "clash_assets_relay" -> service == DiagnosticService.CLASH
        "probe" -> false
        else -> true
    }
}

/** A run can survive Activity recreation in the same process. Measurements are kept in memory. */
internal class ServiceDiagnosticRun(
    val focus: DiagnosticFocus,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val observePlayback: Boolean = focus.symptom?.video == true,
    private val observeFeed: Boolean = focus.symptom == YoutubeSymptom.FEED,
    private val tunnelStatus: () -> TunnelStatus = { TunnelStatus(FixVpnService.youtubeTunnelStats, FixVpnService.running) },
) {
    data class TunnelStatus(val stats: YoutubeTunnelStats?, val running: Boolean)

    val id = UUID.randomUUID().toString()
    private val started = clock()
    private val session = tunnelStatus()
    private val dnsStats = DnsStats.activeSession()
    private val beforeYoutube = session.stats?.takeIf { session.running && focus.service == DiagnosticService.YOUTUBE }?.snapshot()
    private val beforeDns = focus.service.dnsPrefix?.let(dnsStats::snapshot).orEmpty()
    private val beforeTun = dnsStats.countersSnapshot()
    private val telegram = if (focus.service == DiagnosticService.TELEGRAM && session.running) FixVpnService.tg else null
    private val beforeTelegram = telegram?.traffic()
    private val playback = session.stats?.playback?.takeIf {
        session.running && focus.service == DiagnosticService.YOUTUBE && observePlayback
    }
    private val playbackId = playback?.begin()
    private var playbackEndSent = false
    var playbackLines: List<String> = emptyList()
        private set

    private val isFeed = focus.service == DiagnosticService.YOUTUBE && focus.symptom == YoutubeSymptom.FEED
    private val feed = session.stats?.playback?.takeIf { session.running && isFeed && observeFeed }
    private val feedId = feed?.beginFeed()
    private var feedEndSent = false
    @Volatile var feedSample: YoutubePlaybackSocket.FeedSample? = null
        private set
    @Volatile var feedProbe: YoutubeFeedProbe.Result? = null
        private set
    val feedState: String get() = feedSample?.state ?: if (observeFeed) "unavailable" else "skipped"
    val feedUnavailableReason: String
        get() = when {
            sampledLines?.contains("diagnostic.tunnel_sample=session_changed") == true -> "session_changed"
            !session.running -> "vpn_off"
            feed == null -> "socket_unavailable"
            feedId == null -> "begin_failed"
            !feedEndSent -> "end_failed"
            else -> "reply_unavailable"
        }
    val feedLines: List<String>
        get() = if (isFeed) {
            (feedSample?.lines() ?: listOf(ReportFormat.line("tun.youtube.api.state", feedState))) +
                (if (feedState == "unavailable") listOf(ReportFormat.line("tun.youtube.api.sample_error", feedUnavailableReason)) else emptyList()) +
                feedProbe?.lines().orEmpty()
        } else emptyList()

    @Volatile var outsideProbes: List<String>? = null
    var outsideProbeTask: Future<*>? = null
    var sampledLines: List<String>? = null
        private set

    fun finish(): Boolean {
        if (sampledLines != null) return false
        val now = clock()
        val current = tunnelStatus()
        val state = when {
            session != current || dnsStats !== DnsStats.activeSession() -> "session_changed"
            !current.running -> "vpn_off"
            current.stats == null -> "unavailable"
            else -> "observed"
        }
        val sample = buildList {
            add(ReportFormat.line("diagnostic.window_s", (now - started).coerceAtLeast(0) / 1000))
            add(ReportFormat.line("diagnostic.tunnel_sample", state))
            if (state == "observed") {
                if (beforeYoutube != null) current.stats?.let { addAll(it.snapshot().lines(now, beforeYoutube)) }
                focus.service.dnsPrefix?.let { addAll(DnsStats.dnsLines(dnsStats.snapshot(it), beforeDns)) }
                val counters = dnsStats.countersSnapshot()
                val serviceCounters = when (focus.service) {
                    DiagnosticService.ROBLOX -> listOf("quic_roblox")
                    DiagnosticService.CLASH -> listOf("clash_relay_ok", "clash_relay_fallback", "clash_relay_fail")
                    else -> emptyList()
                }
                addAll((commonCounters + serviceCounters).map { key ->
                    ReportFormat.line("tun.window.$key", (counters.getValue(key) - beforeTun.getValue(key)).coerceAtLeast(0))
                })
                if (focus.service == DiagnosticService.TELEGRAM) {
                    if (telegram != null && telegram === FixVpnService.tg && beforeTelegram != null) {
                        val traffic = telegram.traffic()
                        add(ReportFormat.line("telegram.window.handshakes", traffic.handshakes - beforeTelegram.handshakes))
                        add(ReportFormat.line("telegram.window.bytes_to_client", traffic.bytesToClient - beforeTelegram.bytesToClient))
                    } else {
                        add("telegram.window.state=unavailable")
                    }
                }
            }
        }
        sampledLines = if (state == "observed" && (current != tunnelStatus() || dnsStats !== DnsStats.activeSession())) {
            listOf(sample.first(), "diagnostic.tunnel_sample=session_changed")
        } else {
            if (state == "observed" && playbackId != null) playbackEndSent = playback?.end(playbackId) == true
            if (state == "observed" && feedId != null) feedEndSent = feed?.endFeed(feedId) == true
            sample
        }
        if (!feedEndSent && feedId != null) feed?.cancelFeed(feedId)
        return true
    }

    fun collectPlayback() {
        if (focus.service != DiagnosticService.YOUTUBE || !observePlayback) return
        playbackLines = if (playbackEndSent && playbackId != null) {
            playback?.result(playbackId) ?: YoutubePlaybackSocket.unavailable
        } else YoutubePlaybackSocket.unavailable
    }

    fun collectFeed(allowProbe: Boolean) {
        if (!isFeed || feedProbe != null) return
        feedSample = if (feedEndSent && feedId != null) feed?.feedResult(feedId) else null
        val network = session.stats?.dnsNetwork?.invoke()
        val address = network?.recentYoutubeApiAddress(clock())
        val result = when {
            !observeFeed || !allowProbe || Thread.currentThread().isInterrupted -> YoutubeFeedProbe.Result(YoutubeFeedProbe.State.SKIPPED)
            session != tunnelStatus() -> YoutubeFeedProbe.Result(YoutubeFeedProbe.State.SESSION_CHANGED)
            feedSample == null -> YoutubeFeedProbe.Result(YoutubeFeedProbe.State.SAMPLE_UNAVAILABLE)
            network !== session.stats?.dnsNetwork?.invoke() -> YoutubeFeedProbe.Result(YoutubeFeedProbe.State.NETWORK_CHANGED)
            address == null -> YoutubeFeedProbe.Result(YoutubeFeedProbe.State.NO_RECENT_DNS)
            else -> YoutubeFeedProbe.collect(address)
        }
        feedProbe = when {
            result.stage == null -> result
            session != tunnelStatus() -> YoutubeFeedProbe.Result(YoutubeFeedProbe.State.SESSION_CHANGED)
            network !== session.stats?.dnsNetwork?.invoke() -> YoutubeFeedProbe.Result(YoutubeFeedProbe.State.NETWORK_CHANGED)
            else -> result
        }
    }

    companion object {
        private val commonCounters = listOf("tun_dns", "tun_tcp53", "tun_ipv6", "tcp443_syn_to_hev", "quic_unknown", "tun_full")

        // Accessed by the settings UI on the main thread. Keep at most the newest run.
        private var active: ServiceDiagnosticRun? = null

        fun begin(run: ServiceDiagnosticRun): ServiceDiagnosticRun {
            discard(active)
            active = run
            return run
        }

        fun restore(id: String?, focus: DiagnosticFocus?): ServiceDiagnosticRun? =
            active?.takeIf { it.id == id && it.focus == focus }

        fun discard(run: ServiceDiagnosticRun?) {
            run?.outsideProbeTask?.cancel(true)
            run?.playbackId?.let { run.playback?.cancel(it) }
            run?.feedId?.let { run.feed?.cancelFeed(it) }
            if (active === run) active = null
        }
    }
}
