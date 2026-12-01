package com.october.fixer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HelpReportTest {
    @Test
    fun wifiOnlyReportSaysMobileNetworkWasNotAvailable() {
        val report = youtubeReport(
            YoutubeTransportCheck.Result(YoutubeTransportCheck.State.REACHABLE, metered = false, httpCode = 200),
            YoutubeTransportCheck.Result(YoutubeTransportCheck.State.MISSING),
            YoutubeTransportCheck.DataSaver.ON,
            HelpReport.YoutubeQuality.DATA_SAVER,
        )

        val preview = HelpReport.preview(report)
        assertTrue(preview.contains("Wi-Fi — сайт YouTube ответил (HTTP 200)."))
        assertTrue(preview.contains("Мобильная сеть (по данным Android) — активная сеть не видна приложению."))
        assertTrue(preview.contains("Экономия трафика Android — включена."))
        assertTrue(preview.contains("Качество видео в YouTube (со слов пользователя) — «Экономия трафика»."))
        assertFalse(preview.contains("Сводка по сервисам"))
        assertFalse(preview.contains("youtube.probe."))
        assertTrue(report.contains("youtube.probe.mode=low_data"))
        assertTrue(report.contains("youtube.probe.wifi.state=reachable"))
        assertTrue(report.contains("youtube.probe.cellular.state=no_network"))
        assertTrue(report.contains("youtube.android_data_saver=on"))
        assertTrue(report.contains("youtube.video_quality_reported=data_saver"))
    }

    @Test
    fun savedVideoQualityIsOmittedWhenUserChangesSymptomToFeed() {
        val draft = HelpReport.Draft(setOf(DiagnosticService.YOUTUBE), YoutubeSymptom.PLAYBACK, "", HelpReport.YoutubeQuality.DATA_SAVER)
        val feedDraft = draft.copy(symptom = YoutubeSymptom.FEED)
        val video = format(youtubeService(HelpServiceSummary.Youtube(quality = draft.youtubeQuality.forSymptom(draft.symptom))))
        val feed = format(youtubeService(HelpServiceSummary.Youtube(quality = feedDraft.youtubeQuality.forSymptom(feedDraft.symptom))))

        assertTrue(video.contains("youtube.video_quality_reported=data_saver"))
        assertTrue(HelpReport.preview(video).contains("«Экономия трафика»"))
        assertFalse(feed.contains("youtube.video_quality_reported="))
        assertFalse(HelpReport.preview(feed).contains("Качество видео"))
    }

    @Test
    fun mobileFailureAndNetworkLossStaySeparateFromUnavailableNetwork() {
        val report = youtubeReport(
            YoutubeTransportCheck.Result(YoutubeTransportCheck.State.LOST, metered = false),
            YoutubeTransportCheck.Result(YoutubeTransportCheck.State.TLS_FAILED, metered = true),
        )

        assertTrue(report.contains("youtube.probe.wifi.state=network_lost"))
        assertTrue(report.contains("youtube.probe.cellular.state=tls_failed"))
        assertTrue(report.contains("youtube.probe.cellular.metered=true"))
        assertTrue(report.contains("youtube.video_quality_reported=unknown"))
        assertFalse(report.contains("no_network"))
    }

    @Test
    fun offlineAndPolicyRestrictionDoNotInventReachabilityResults() {
        val offline = YoutubeTransportCheck.Result(YoutubeTransportCheck.State.MISSING)
        val report = youtubeReport(offline, offline)
        assertTrue(report.contains("youtube.probe.wifi.state=no_network"))
        assertTrue(report.contains("youtube.probe.cellular.state=no_network"))
        assertFalse(report.contains(".http="))

        val restricted = youtubeReport(offline, YoutubeTransportCheck.Result(YoutubeTransportCheck.State.RESTRICTED))
        assertTrue(restricted.contains("Android ограничил доступ к сети"))
        assertTrue(restricted.contains("youtube.probe.cellular.state=restricted"))
    }

    @Test
    fun nonSuccessHttpResponsesStayInconclusive() {
        assertEquals(YoutubeTransportCheck.State.REACHABLE to 204, YoutubeTransportCheck.httpResult(204))
        assertEquals(YoutubeTransportCheck.State.HTTP_RESPONSE to 302, YoutubeTransportCheck.httpResult(302))
        assertEquals(YoutubeTransportCheck.State.HTTP_RESPONSE to 403, YoutubeTransportCheck.httpResult(403))
        assertEquals(YoutubeTransportCheck.State.HTTP_RESPONSE to 503, YoutubeTransportCheck.httpResult(503))
        assertEquals(YoutubeTransportCheck.State.IO_FAILED to null, YoutubeTransportCheck.httpResult(-1))
    }

    @Test
    fun feedReportShowsTlsAlertsEvenWhenTcpAndIncomingDataWereObserved() {
        val feed = YoutubePlaybackSocket.FeedSample(60_004, 41, 0, 41, 41, 0, 41, 0, 287)
        val result = YoutubeFeedProbe.Result(YoutubeFeedProbe.State.FAILED, YoutubeFeedProbe.Stage.TLS)
        val service = youtubeService(
            HelpServiceSummary.Youtube(
                symptom = "Не загружается лента или поиск", feed = HelpReport.Feed(feed.state, feed, result),
            ),
        )
        val report = format(service)
        assertTrue(report.contains("TCP подтверждён в 41"))
        assertTrue(report.contains("Первые ответы TLS — ServerHello 0, Alert 41."))
        assertTrue(report.contains("через локальный SOCKS (HEAD) после замера — сбой соединения (рукопожатие TLS)"))
        assertFalse(report.contains("HTTP-ответ"))
    }

    @Test
    fun missingSecondaryNetworkCallbackDoesNotPreventForegroundCheck() {
        assertEquals(null, YoutubeTransportCheck.preflight(null, unrestricted = true, internet = true, notSuspended = true))
        assertEquals(YoutubeTransportCheck.State.RESTRICTED,
            YoutubeTransportCheck.preflight(true, unrestricted = true, internet = true, notSuspended = true))
        assertEquals(YoutubeTransportCheck.State.RESTRICTED,
            YoutubeTransportCheck.preflight(null, unrestricted = false, internet = true, notSuspended = true))
        assertEquals(YoutubeTransportCheck.State.NO_INTERNET_ROUTE,
            YoutubeTransportCheck.preflight(null, unrestricted = true, internet = false, notSuspended = true))
        assertEquals(YoutubeTransportCheck.State.SUSPENDED,
            YoutubeTransportCheck.preflight(null, unrestricted = true, internet = true, notSuspended = false))
    }

    @Test
    fun proxyIsReportedWithoutAttributingItsUpstreamToWifi() {
        val report = youtubeReport(
            YoutubeTransportCheck.Result(YoutubeTransportCheck.State.PROXY, metered = false),
            YoutubeTransportCheck.Result(YoutubeTransportCheck.State.MISSING),
        )

        assertTrue(report.contains("Wi-Fi — из-за прокси маршрут до YouTube по этой сети не подтверждён."))
        assertTrue(report.contains("youtube.probe.wifi.state=proxy_route_unverified"))
        assertFalse(report.contains("youtube.probe.wifi.http="))
    }

    private fun youtubeReport(
        wifi: YoutubeTransportCheck.Result,
        cellular: YoutubeTransportCheck.Result,
        saver: YoutubeTransportCheck.DataSaver = YoutubeTransportCheck.DataSaver.UNKNOWN,
        quality: HelpReport.YoutubeQuality = HelpReport.YoutubeQuality.UNKNOWN,
    ): String {
        return format(youtubeService(HelpServiceSummary.Youtube(
            transport = YoutubeTransportCheck.Report(wifi, cellular, saver), quality = quality,
        )))
    }

    private fun youtubeService(youtube: HelpServiceSummary.Youtube) =
        HelpServiceSummary(DiagnosticService.YOUTUBE, "YouTube", youtube = youtube)

    private fun format(vararg services: HelpServiceSummary): String {
        val unknown = NetworkFacts.HelpConnection(NetworkFacts.HelpNetworkState.UNKNOWN)
        return HelpReport.format(emptyList(), "", summary = HelpReport.Summary(
            services.toList(), unknown, unknown, unknown,
        ))
    }

    @Test
    fun selectedSectionsAndCommentStaySeparateFromTheDiagnosticFields() {
        val report = HelpReport.format(
            listOf(
                "youtube" to "diagnostic.service=youtube\nprobe.scope=outside_vpn\ninvalid=не включать",
                "telegram" to "diagnostic.service=telegram\nprobe.scope=none",
            ),
            "Видео не открывается\nprobe.scope=\u202Einside_vpn",
        )

        assertTrue(report.contains("[youtube]\ndiagnostic.service=youtube\nprobe.scope=outside_vpn"))
        assertTrue(report.contains("[telegram]\ndiagnostic.service=telegram\nprobe.scope=none"))
        assertTrue(report.contains("Комментарий пользователя\nВидео не открывается probe.scope= inside_vpn"))
        assertTrue(report.contains("вне VPN"))
        assertFalse(report.contains("[roblox]"))
        assertFalse(report.contains("invalid="))
        assertFalse(report.contains("\u202E"))
    }

    @Test
    fun commentIsOmittedWhenBlankAndBoundedWhenPresent() {
        val sections = listOf("other" to "diagnostic.service=other")
        val blank = HelpReport.format(sections, "\r\n\t")
        val full = HelpReport.format(sections, "я".repeat(HelpReport.COMMENT_LIMIT + 50))

        assertFalse(blank.contains("Комментарий пользователя"))
        assertEquals("я".repeat(HelpReport.COMMENT_LIMIT),
            full.substringAfter("Комментарий пользователя\n").substringBefore('\n'))
    }

    @Test
    fun startupTimeoutReportExplainsThatChecksWereSkipped() {
        val report = HelpReport.format(
            listOf("other" to "probe.scope=none\nprobe.state=skipped_vpn_start"),
            "",
            HelpReport.StartupFailure.TIMEOUT,
        )

        assertTrue(report.contains("Проверки сервисов пропущены."))
        assertTrue(report.contains("diagnostic.startup=timeout"))
        assertTrue(report.contains("probe.state=skipped_vpn_start"))
        assertFalse(report.contains("вне VPN"))
    }

    @Test
    fun offlineReportKeepsSelectedServicesSymptomAndComment() {
        val offline = NetworkFacts.HelpConnection(NetworkFacts.HelpNetworkState.OFFLINE, "none")
        val report = HelpReport.format(
            listOf("youtube" to "diagnostic.symptom=freezes\nprobe.state=skipped_offline", "roblox" to "probe.state=skipped_offline"),
            "Зависает после заставки",
            summary = HelpReport.Summary(
                listOf(
                    youtubeService(HelpServiceSummary.Youtube(
                        symptom = "Видео зависает при просмотре", playback = HelpReport.Playback.SKIPPED,
                    )).copy(sampleSkip = HelpReport.Checks.OFFLINE.code),
                    HelpServiceSummary(
                        DiagnosticService.ROBLOX, "Roblox", HelpReport.Checks.OFFLINE,
                        sampleSkip = HelpReport.Checks.OFFLINE.code,
                    ),
                ),
                offline, offline, offline,
            ),
        )

        assertTrue(report.contains("[youtube]\ndiagnostic.symptom=freezes\nprobe.state=skipped_offline"))
        assertTrue(report.contains("[roblox]\nprobe.state=skipped_offline"))
        assertTrue(report.contains("Комментарий пользователя\nЗависает после заставки\n"))
        assertTrue(report.indexOf("Зависает после заставки") < report.indexOf("[youtube]"))
        val preview = HelpReport.preview(report)
        assertTrue(preview.contains("Выбрано: YouTube, Roblox"))
        assertTrue(preview.contains("Симптом YouTube со слов пользователя — Видео зависает при просмотре"))
        assertTrue(preview.contains("Замер воспроизведения пропущен."))
        assertFalse(preview.contains("network."))
        assertFalse(preview.contains("Зависает после заставки"))
    }

    @Test
    fun unvalidatedWifiAndLaterNetworkLossRemainDistinct() {
        val wifi = NetworkFacts.HelpConnection(NetworkFacts.HelpNetworkState.UNVALIDATED, "wifi")
        val offline = NetworkFacts.HelpConnection(NetworkFacts.HelpNetworkState.OFFLINE, "none")
        val service = youtubeService(HelpServiceSummary.Youtube(
            symptom = "Видео не запускается", playback = HelpReport.Playback.CONNECTION_FAILURES,
        ))
        val summary = HelpReport.Summary(listOf(service), wifi, wifi, offline)
        val report = HelpReport.format(emptyList(), "", summary = summary)

        assertTrue(report.contains("Wi-Fi, Android не подтвердил доступ к интернету."))
        assertTrue(report.contains("network.check.state=unvalidated"))
        assertTrue(report.contains("network.end.state=offline"))
        assertTrue(report.contains("Подключение к концу сбора: нет подключения."))
        assertTrue(report.contains("сбои TCP-подключений YouTube"))
        assertEquals(false, wifi.validated)
        assertEquals("unknown", offline.validated)
    }

    @Test
    fun playbackSummariesDistinguishMissingCountersAndNoMatchedTraffic() {
        assertEquals(HelpReport.Playback.UNAVAILABLE, HelpReport.playbackResult(emptyList()))
        assertEquals(HelpReport.Playback.UNAVAILABLE, HelpReport.playbackResult(YoutubePlaybackSocket.unavailable))
        assertEquals(HelpReport.Playback.NO_MATCHED_TRAFFIC, HelpReport.playbackResult(listOf("tun.youtube.tcp_state=unknown", "tun.youtube.rx_bytes=0")))
        assertEquals(HelpReport.Playback.TRAFFIC, HelpReport.playbackResult(listOf("tun.youtube.tcp_state=existing", "tun.youtube.rx_bytes=0")))
        assertEquals(HelpReport.Playback.DATA, HelpReport.playbackResult(listOf("tun.youtube.tcp_state=unknown", "tun.youtube.rx_bytes=1024")))
        assertEquals(HelpReport.Playback.CONNECTION_FAILURES, HelpReport.playbackResult(listOf("tun.youtube.tcp_state=failed", "tun.youtube.rx_bytes=0")))
        assertEquals(HelpReport.Playback.DATA_AND_FAILURES, HelpReport.playbackResult(listOf("tun.youtube.tcp_state=mixed", "tun.youtube.rx_bytes=1024")))
    }

    @Test
    fun recoveredWifiDoesNotHideAnObservedInterruptionDuringPlayback() {
        val wifi = NetworkFacts.HelpConnection(NetworkFacts.HelpNetworkState.VALIDATED, "wifi")
        val service = youtubeService(HelpServiceSummary.Youtube(
            symptom = "Видео не запускается", playback = HelpReport.Playback.TRAFFIC,
        )).copy(guided = true, window = listOf("diagnostic.window_s=13", "diagnostic.tunnel_sample=observed"))
        val summary = HelpReport.Summary(listOf(service), wifi, wifi, wifi, reproductionNetworkLost = true)
        val report = HelpReport.format(emptyList(), "", summary = summary)

        assertTrue(report.contains("Физическое подключение пропало во время замера."))
        assertTrue(report.contains("diagnostic.playback_network_lost=true"))
        assertTrue(report.contains("network.end.state=validated"))
    }

    @Test
    fun onlyGuidedVideoWindowMarksNetworkLossAsPlaybackLoss() {
        val wifi = NetworkFacts.HelpConnection(NetworkFacts.HelpNetworkState.VALIDATED, "wifi")
        val unavailable = listOf("diagnostic.window_s=3", "diagnostic.tunnel_sample=session_changed")
        val quickService = youtubeService(HelpServiceSummary.Youtube(playback = HelpReport.Playback.SKIPPED))
            .copy(window = unavailable)
        val guidedService = quickService.copy(guided = true,
            youtube = HelpServiceSummary.Youtube(playback = HelpReport.Playback.UNAVAILABLE))
        val quick = HelpReport.format(emptyList(), "", summary = HelpReport.Summary(
            listOf(quickService), wifi, wifi, wifi, reproductionNetworkLost = true,
        ))
        val guided = HelpReport.format(emptyList(), "", summary = HelpReport.Summary(
            listOf(guidedService), wifi, wifi, wifi, reproductionNetworkLost = true,
        ))

        assertTrue(quick.contains("diagnostic.reproduction_network_lost=true"))
        assertFalse(quick.contains("diagnostic.playback_network_lost=true"))
        assertTrue(guided.contains("diagnostic.playback_network_lost=true"))
        assertFalse(guided.contains("diagnostic.reproduction_network_lost=true"))
    }

    @Test
    fun guidedReportDistinguishesAppLaunchOutcomes() {
        val report = format(
            HelpServiceSummary(DiagnosticService.TELEGRAM, "Telegram", guided = true, launch = true),
            HelpServiceSummary(DiagnosticService.ROBLOX, "Roblox", guided = true, launch = false),
            HelpServiceSummary(DiagnosticService.BRAWL, "Brawl Stars", guided = true),
        )

        assertTrue(report.contains("Команда открыть приложение — Android принял команду."))
        assertTrue(report.contains("Команда открыть приложение — SV Fixer не удалось передать команду Android."))
        assertTrue(report.contains("Команда открыть приложение — нет записи о запуске команды."))
        assertTrue(report.contains("Фактическое открытие приложения и повтор сбоя требуют подтверждения пользователя."))
    }

    @Test
    fun vpnOffAndSessionChangeDoNotReadAsZeroMeasuredTraffic() {
        val roblox = HelpServiceSummary(DiagnosticService.ROBLOX, "Roblox", guided = true)
        val observed = format(roblox.copy(window = listOf(
            "diagnostic.window_s=14", "diagnostic.tunnel_sample=observed", "tun.window.quic_roblox=0",
        )))
        val off = format(roblox.copy(window = listOf("diagnostic.window_s=14", "diagnostic.tunnel_sample=vpn_off")))
        val restart = format(roblox.copy(window = listOf("diagnostic.window_s=14", "diagnostic.tunnel_sample=session_changed")))
        val missing = format(roblox.copy(window = listOf("diagnostic.window_s=14", "diagnostic.tunnel_sample=unavailable")))

        assertTrue(observed.contains("Окно для повтора сбоя — 14 с."))
        assertTrue(observed.contains("получены за это окно в одной сессии"))
        assertTrue(observed.contains("UDP/443 в туннеле — 0 пакетов Roblox"))
        assertTrue(observed.contains("Часть трафика могла пройти вне измеряемого пути."))
        assertTrue(observed.contains("Учтённые попытки DNS A в туннеле (кэш и резолверы) — 0 за окно."))
        assertTrue(off.contains("VPN был выключен, данные окна недоступны"))
        assertTrue(restart.contains("сессия VPN сменилась или прервалась"))
        assertTrue(missing.contains("Счётчики VPN — данные окна недоступны."))
        listOf(off, restart, missing).forEach {
            assertFalse(it.contains("0 пакетов Roblox"))
            assertFalse(it.contains("Учтённые попытки DNS A в туннеле"))
        }
    }

    @Test
    fun youtubeAaaaRequestsAreObservedEvenWithZeroCountedAAttempts() {
        val stats = YoutubeTunnelStats()
        val before = stats.snapshot()
        stats.query(YoutubeTunnelStats.Target.API, YoutubeTunnelStats.Type.AAAA, 1000)
        stats.reply(YoutubeTunnelStats.Target.API, YoutubeTunnelStats.Type.AAAA, 0, 1)
        val sample = listOf("diagnostic.window_s=3", "diagnostic.tunnel_sample=observed")
        val service = youtubeService(HelpServiceSummary.Youtube())
        val observed = format(service.copy(window = sample + stats.snapshot().lines(3000, before)))
        val missing = format(service.copy(window = sample))

        assertTrue(observed.contains("Учтённые попытки DNS A в туннеле (кэш и резолверы) — 0 за окно."))
        assertTrue(observed.contains("Запросы к доменам YouTube по UDP/53 в туннеле — A 0, AAAA 1, HTTPS 0."))
        assertTrue(missing.contains("Запросы к доменам YouTube по UDP/53 в туннеле — данные окна недоступны."))
        assertFalse(missing.contains("AAAA 0"))
    }

    @Test
    fun mixedProbeOutcomesKeepDnsAnswersAndCompletedTcpAttemptsSeparate() {
        val ready = DnsOutcome("noerror", 1, 17)
        val empty = DnsOutcome("noerror", 0, 25)
        val timeout = DnsOutcome("timeout", 0, 1200)
        val interrupted = DnsOutcome("timeout", 0, 0)
        val roblox = HelpServiceSummary(
            DiagnosticService.ROBLOX, "Roblox", HelpReport.Checks.ATTEMPTED,
            window = listOf("diagnostic.window_s=6", "diagnostic.tunnel_sample=observed"),
            probes = listOf(
                probeLine("www.roblox.com", ready, timeout, 0, 2, "sys", 1),
                probeLine("tr.rbxcdn.com", empty, timeout, 0, 0),
                probeLine("tr.rbxcdn.com_aaaa", ready, empty, 0, 0),
                "probe.t0_rbxcdn_com=skip",
                probeLine("c0.rbxcdn.com", interrupted, interrupted, 0, 0),
                "probe.thumbnails_roblox_com=error",
            ),
        )
        val report = format(roblox)

        assertTrue(report.contains("Активные проверки вне VPN после замера"))
        assertTrue(report.contains("системный DNS — записей в ответе — 1 (17 мс) · DoH — тайм-аут (1200 мс)"))
        assertTrue(report.contains("TCP/443 — успешно 0 из 1 завершённых, всего выбрано 2 адресов, адреса из системного DNS"))
        assertTrue(report.contains("TCP/443 — пропущен, подходящих IPv4-адресов нет"))
        assertFalse(report.lineSequence().first { it.contains("tr, DNS IPv6") }.contains("TCP/"))
        assertTrue(report.contains("CDN Roblox (t0) — проверка не началась в пределах общего лимита времени."))
        assertTrue(report.contains("CDN Roblox (c0) — общий лимит времени истёк до получения результата."))
        assertTrue(report.contains("Эскизы Roblox — не удалось собрать результат проверки."))
        assertFalse(HelpReport.preview(report).contains("TCP/443"))
    }

    @Test
    fun blockedChecksAndZeroTelegramCountersRemainDifferentFacts() {
        val report = format(
            HelpServiceSummary(DiagnosticService.CLASH, "Clash Royale", HelpReport.Checks.RESTRICTED),
            HelpServiceSummary(
                DiagnosticService.TELEGRAM, "Telegram",
                window = listOf("diagnostic.window_s=9", "diagnostic.tunnel_sample=observed",
                    "telegram.window.handshakes=0", "telegram.window.bytes_to_client=0"),
                technical = "telegram.local=listening\ntelegram.relay=not_used",
            ),
        )

        assertTrue(report.contains("DNS/TCP пропущены из-за ограничений доступа к сети"))
        assertTrue(report.contains("0 принятых рукопожатий и 0 байт передано клиенту"))
        assertTrue(report.contains("локальный прокси — слушает входящие подключения"))
        assertTrue(report.contains("ретранслятора — результат подключения ещё не записан"))
        assertFalse(report.contains("Игровой сервер —"))
    }

    @Test
    fun feedPreviewSeparatesNoMatchedTrafficFromAnActiveCheckSkipOrSocksError() {
        val passive = YoutubePlaybackSocket.FeedSample(8000, 0, 0, 0, 0, 0, 0, 0, 0)
        val skipped = HelpReport.Feed(
            passive.state, passive, YoutubeFeedProbe.Result(YoutubeFeedProbe.State.SKIPPED),
            skip = HelpReport.Feed.Skip.BACKGROUND,
        )
        val rejected = skipped.copy(probe = YoutubeFeedProbe.Result(
            YoutubeFeedProbe.State.SOCKS_REJECTED, YoutubeFeedProbe.Stage.TCP, socksCode = 5,
        ))
        val skipPreview = HelpReport.preview(format(youtubeService(HelpServiceSummary.Youtube(feed = skipped))))
        val errorPreview = HelpReport.preview(format(youtubeService(HelpServiceSummary.Youtube(feed = rejected))))

        assertTrue(skipPreview.contains("прокси SV Fixer не распознал соединений с API YouTube"))
        assertTrue(skipPreview.contains("Активная проверка API YouTube пропущена — SV Fixer был в фоне."))
        assertTrue(errorPreview.contains("TCP-подключение через прокси, код SOCKS 5"))
        assertFalse(errorPreview.contains("SV Fixer был в фоне"))
    }

    @Test
    fun failedFeedWindowCommandsDescribeSendFailure() {
        val feed = HelpReport.Feed("unavailable", null, null, sampleError = "begin_failed")
        val failedStart = format(youtubeService(HelpServiceSummary.Youtube(feed = feed)))
        val failedEnd = format(youtubeService(HelpServiceSummary.Youtube(feed = feed.copy(sampleError = "end_failed"))))

        assertTrue(failedStart.contains("не удалось отправить команду начала замера"))
        assertTrue(failedEnd.contains("не удалось отправить команду завершения замера"))
    }

    @Test
    fun summaryIgnoresProbeHostsAndRouteFactsOutsideSelectedService() {
        val network = NetworkFacts.HelpConnection(NetworkFacts.HelpNetworkState.UNKNOWN)
        val summary = HelpReport.Summary(listOf(HelpServiceSummary(
            DiagnosticService.BRAWL, "Brawl Stars", HelpReport.Checks.ATTEMPTED,
            window = listOf("diagnostic.window_s=5", "diagnostic.tunnel_sample=observed", "dns.clash.system.timeout=2/avg500"),
            technical = "vpn.route.brawl=routed\nvpn.route.roblox=not_routed\ntelegram.local=bad_secret",
            probes = listOf("probe.some_private_host=error", "probe.www_roblox_com=error", "probe.game_brawlstarsgame_com=skip"),
        )), network, network, network)
        val report = HelpReport.format(
            listOf("brawl" to "diagnostic.service=brawl"), "Сбой\n\u202Eпосле входа", summary = summary,
        )

        assertTrue(report.contains("Выбрано: Brawl Stars"))
        assertTrue(report.contains("Настройки маршрутизации на момент отчёта — пакет сервиса есть в списке приложений VPN."))
        assertTrue(report.contains("Симптом — см. общий комментарий пользователя."))
        assertTrue(report.contains("Сбой  после входа"))
        assertTrue(report.contains("[brawl]\ndiagnostic.service=brawl"))
        assertFalse(report.contains("Roblox"))
        assertFalse(report.contains("Telegram"))
        assertFalse(report.contains("some_private_host"))
        assertFalse(report.contains("тайм-ауты"))
        assertFalse(report.contains("\u202E"))
    }
}
