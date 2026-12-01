package com.october.fixer

/** Human-readable facts for one selected service, from the same capture as its technical section. */
internal data class HelpServiceSummary(
    val service: DiagnosticService,
    val title: String,
    val checks: HelpReport.Checks = HelpReport.Checks.NOT_APPLICABLE,
    val guided: Boolean = false,
    val launch: Boolean? = null,
    val sampleSkip: String? = null,
    val window: List<String> = emptyList(),
    val probes: List<String> = emptyList(),
    val technical: String = "",
    val youtube: Youtube? = null,
) {
    val hasObservedWindow: Boolean get() = "diagnostic.tunnel_sample=observed" in window

    data class Youtube(
        val symptom: String? = null,
        val transport: YoutubeTransportCheck.Report? = null,
        val quality: HelpReport.YoutubeQuality? = null,
        val playback: HelpReport.Playback? = null,
        val feed: HelpReport.Feed? = null,
    )

    fun lines(hasComment: Boolean): List<String> = buildList {
        val youtube = youtube.takeIf { service == DiagnosticService.YOUTUBE }
        val sample = fields(window.asSequence())
        val facts = fields(technical.lineSequence())
        add("— $title")
        if (youtube?.symptom == null) {
            add(if (hasComment) "  Симптом — см. общий комментарий пользователя." else "  Описание симптома отсутствует.")
        }
        add("  ${windowDescription(sample["diagnostic.window_s"]?.toLongOrNull())}")
        if (sampleSkip == null) {
            add("  Счётчики VPN — " + when (sample["diagnostic.tunnel_sample"]) {
                "observed" -> "получены за это окно в одной сессии."
                "session_changed" -> "сессия VPN сменилась или прервалась, данные окна недоступны."
                "vpn_off" -> "VPN был выключен, данные окна недоступны."
                else -> "данные окна недоступны."
            })
        }
        if (guided && service != DiagnosticService.OTHER) {
            add("  Команда открыть приложение — " + when (launch) {
                true -> "Android принял команду."
                false -> "SV Fixer не удалось передать команду Android."
                null -> "нет записи о запуске команды."
            })
        }
        if (hasObservedWindow) addAll(windowTraffic(sample))
        addAll(routeLines(facts))
        youtube?.let { addAll(youtubeLines(it)) }
        if (service != DiagnosticService.YOUTUBE) addAll(probeLines())
    }

    private fun youtubeLines(youtube: Youtube): List<String> = buildList {
        val transport = youtube.transport?.lines().orEmpty()
        val (technical, descriptions) = transport.partition(ReportFormat.LINE::matches)
        val status = buildList {
            youtube.symptom?.let { add("Симптом YouTube со слов пользователя — $it") }
            youtube.playback?.let { add(it.text) }
            youtube.feed?.let { addAll(it.lines()) }
            addAll(descriptions)
            youtube.quality?.let { add("Качество видео в YouTube (со слов пользователя) — ${it.text}.") }
        }
        if (status.isNotEmpty()) {
            add(HelpReport.YOUTUBE_STATUS_HEADING)
            status.forEach { add(HelpReport.YOUTUBE_STATUS_INDENT + it) }
        }
        addAll(technical)
        youtube.quality?.let { add(ReportFormat.line("youtube.video_quality_reported", it.code)) }
    }

    private fun windowDescription(seconds: Long?): String {
        when (sampleSkip) {
            HelpReport.Checks.OFFLINE.code -> return "Замер пропущен из-за отсутствия физического подключения."
            HelpReport.Checks.VPN_START.code -> return "Замер пропущен, потому что VPN не подключился."
            HelpReport.Checks.LOCAL.code -> return "Выбран локальный сбор без замера."
            "unavailable" -> return "Данные окна замера потеряны при перезапуске приложения."
        }
        if (seconds == null || seconds < 0) return "Длительность замера неизвестна."
        val mode = if (guided) "Окно для повтора сбоя" else "Короткий замер без открытия приложений из SV Fixer"
        val duration = if (seconds == 0L) "менее 1 с" else "$seconds с"
        return "$mode — $duration."
    }

    private fun windowTraffic(sample: Map<String, String>): List<String> = buildList {
        service.dnsPrefix?.let { prefix ->
            val outcomes = sample.keys.filter { it.startsWith("dns.$prefix") }.map { it.substringAfterLast('.') }.toSet()
            val seen = dnsOutcomes.filter { it.first in outcomes }.joinToString { it.second }
            add("  Учтённые попытки DNS A в туннеле (кэш и резолверы) — " +
                if (seen.isEmpty()) "0 за окно." else "$seen.")
        }
        when (service) {
            DiagnosticService.YOUTUBE -> add("  Запросы к доменам YouTube по UDP/53 в туннеле — ${youtubeDnsQueries(sample)}.")
            DiagnosticService.ROBLOX -> sample["tun.window.quic_roblox"]?.toLongOrNull()?.let {
                add("  UDP/443 в туннеле — $it пакетов Roblox. Вход в игру требует отдельной проверки.")
            }
            DiagnosticService.CLASH -> {
                val opened = sample["tun.window.clash_relay_ok"]?.toLongOrNull()
                val errors = sample["tun.window.clash_relay_fail"]?.toLongOrNull()
                val direct = sample["tun.window.clash_relay_fallback"]?.toLongOrNull()
                if (opened != null && errors != null && direct != null) {
                    add("  Ресурсы игры — $opened открытых соединений с ретранслятором, $errors ошибок подключения, $direct прямых попыток.")
                }
            }
            DiagnosticService.TELEGRAM -> {
                val handshakes = sample["telegram.window.handshakes"]?.toLongOrNull()
                val bytes = sample["telegram.window.bytes_to_client"]?.toLongOrNull()
                add(if (handshakes != null && bytes != null) {
                    "  Локальный прокси за окно — $handshakes принятых рукопожатий и $bytes байт передано клиенту."
                } else {
                    "  Счётчики локального прокси за окно недоступны."
                })
            }
            else -> Unit
        }
    }

    private fun youtubeDnsQueries(sample: Map<String, String>): String {
        val unavailable = "данные окна недоступны"
        val targets = YoutubeTunnelStats.Target.entries.map {
            sample["tun.youtube.dns.${it.key}"]?.split(' ') ?: return unavailable
        }
        return YoutubeTunnelStats.Type.entries.map { type ->
            val counts = targets.map { target ->
                target.firstOrNull { it.startsWith("${type.key}:") }
                    ?.substringAfter(':')?.substringBefore('/')?.toLongOrNull() ?: return unavailable
            }
            "${type.name} ${counts.sum()}"
        }.joinToString()
    }

    private fun routeLines(facts: Map<String, String>): List<String> = buildList {
        val route = when (facts["vpn.route.${service.key}"]) {
            "routed" -> "пакет сервиса есть в списке приложений VPN"
            "not_routed" -> "пакета сервиса нет в списке приложений VPN"
            "not_installed" -> "Android не обнаружил установленное приложение"
            "vpn_off" -> "VPN выключен"
            else -> null
        }
        if (route != null) add("  Настройки маршрутизации на момент отчёта — $route.")
        if (service == DiagnosticService.TELEGRAM) {
            val local = when (facts["telegram.local"]) {
                "off" -> "выключен"
                "listening" -> "слушает входящие подключения"
                "port_in_use" -> "порт занят"
                "listener_failed" -> "сбой локального прокси"
                "bad_secret" -> "локальный прокси отклонил настройку ключа"
                else -> "состояние неизвестно"
            }
            add("  На момент отчёта локальный прокси — $local.")
            add("  Последний статус ретранслятора — ${relayDescription(facts["telegram.relay"])}.")
        }
        if (service == DiagnosticService.CLASH) {
            facts["clash.relay"]?.let { add("  Последний статус ретранслятора игры — ${relayDescription(it)}.") }
        }
    }

    private fun relayDescription(code: String?): String = when (code) {
        "off" -> "выключен"
        "not_used" -> "результат подключения ещё не записан"
        "ok" -> "от ретранслятора получены данные"
        "listener_failed" -> "сбой локального прокси"
        null -> "состояние неизвестно"
        else -> TgBridge.relayErrorMessage(code)?.replaceFirstChar { it.lowercaseChar() }.orEmpty()
    }

    private fun probeLines(): List<String> {
        val hosts = DiagnosticFocus(service).hosts
        if (hosts.isEmpty()) return listOf("  Отдельная активная проверка DNS/TCP для этого сервиса не предусмотрена.")
        if (checks != HelpReport.Checks.ATTEMPTED) return listOf("  ${checks.text}")
        val readings = fields(probes.asSequence())
        val header = if (window.isNotEmpty()) "Активные проверки вне VPN после замера" else "Отдельные активные проверки вне VPN"
        return listOf("  $header") + hosts.flatMap(Diagnostics::probeNames).map { host ->
            val raw = readings[probeKey(host)]
            val ipv6 = host.endsWith("_aaaa")
            val detail = when (val result = raw?.let(::parseProbeReading)) {
                ProbeReading.Skipped -> "проверка не началась в пределах общего лимита времени"
                ProbeReading.NoNetwork -> "проверка пропущена из-за отсутствия физической сети"
                is ProbeReading.Measured -> when {
                    result.deadlineExceeded -> "общий лимит времени истёк до получения результата"
                    else -> listOfNotNull(
                        "системный DNS — ${dnsDescription(result.system)}",
                        "DoH — ${dnsDescription(result.doh)}",
                        if (ipv6) null else "TCP/${Diagnostics.probePort(host)} — ${tcpDescription(result)}",
                    ).joinToString(" · ")
                }
                null -> if (raw == "error") "не удалось собрать результат проверки" else "результат недоступен"
            }
            "    ${probeTitle(host)} — $detail."
        }
    }

    private fun dnsDescription(outcome: DnsOutcome): String {
        val detail = when (outcome.rcode) {
            "noerror" -> if (outcome.answers > 0) "записей в ответе — ${outcome.answers}" else "пустой ответ"
            "nxdomain" -> "домен не найден (NXDOMAIN)"
            "servfail" -> "ошибка DNS-сервера (SERVFAIL)"
            "refused" -> "сервер отклонил запрос (REFUSED)"
            "timeout" -> "тайм-аут"
            "error" -> "ошибка запроса"
            else -> "исход неизвестен"
        }
        return "$detail (${outcome.ms} мс)"
    }

    private fun tcpDescription(result: ProbeReading.Measured): String {
        if (result.connectAll == 0) return "пропущен, подходящих IPv4-адресов нет"
        val checked = result.connectChecked ?: return "число завершённых попыток неизвестно"
        if (checked == 0) return "за отведённое время завершено 0 из ${result.connectAll} попыток"
        val total = if (checked < result.connectAll) ", всего выбрано ${result.connectAll} адресов" else ""
        val source = when (result.connectSource) {
            "sys" -> ", адреса из системного DNS"
            "doh" -> ", адреса из DoH"
            else -> ""
        }
        return "успешно ${result.connectOk} из $checked завершённых$total$source"
    }

    private fun probeTitle(host: String) = when (host) {
        "www.roblox.com" -> "Сайт Roblox"
        "tr.rbxcdn.com" -> "CDN Roblox (tr, IPv4)"
        "tr.rbxcdn.com_aaaa" -> "CDN Roblox (tr, DNS IPv6)"
        "t0.rbxcdn.com" -> "CDN Roblox (t0)"
        "c0.rbxcdn.com" -> "CDN Roblox (c0)"
        "thumbnails.roblox.com" -> "Эскизы Roblox"
        "game.brawlstarsgame.com", "game.clashroyaleapp.com" -> "Игровой сервер"
        "game-assets.brawlstarsgame.com", "game-assets.clashroyaleapp.com" -> "Сервер ресурсов"
        else -> "Точка проверки"
    }

    companion object {
        private val dnsOutcomes = listOf(
            "ok" to "успешные попытки", "empty" to "пустые ответы", "nxdomain" to "не найдено имя",
            "timeout" to "тайм-ауты", "servfail" to "ошибки DNS-сервера", "error" to "ошибки запросов",
        )

        private fun fields(lines: Sequence<String>) = lines.filter(ReportFormat.LINE::matches)
            .associate { it.substringBefore('=') to it.substringAfter('=') }
    }
}
