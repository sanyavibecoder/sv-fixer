package com.october.fixer

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.util.Locale

internal object HelpReport {
    const val COMMENT_LIMIT = 500
    const val YOUTUBE_STATUS_HEADING = "  Статус YouTube"
    const val YOUTUBE_STATUS_INDENT = "    "

    enum class StartupFailure(val code: String) {
        FAILED("failed"), TIMEOUT("timeout"), PERMISSION_DENIED("permission_denied"),
    }

    enum class Checks(val code: String, val text: String) {
        ATTEMPTED("attempted", "Запущены проверки DNS/TCP вне VPN."),
        OFFLINE("skipped_offline", "Проверки DNS/TCP пропущены. Нет подключения."),
        NO_NETWORK("skipped_network_unknown", "Проверки DNS/TCP пропущены. Физическую сеть определить не удалось."),
        LOCAL("skipped_local", "Проверки DNS/TCP пропущены при локальном сборе."),
        VPN_START("skipped_vpn_start", "Проверки DNS/TCP пропущены. VPN не подключился."),
        LIMITED("skipped_limited", "Дополнительные проверки DNS/TCP пропущены для экономии трафика."),
        RESTRICTED("skipped_restricted", "Дополнительные проверки DNS/TCP пропущены из-за ограничений доступа к сети."),
        PROXY("skipped_proxy", "Дополнительные проверки DNS/TCP пропущены из-за настроек прокси."),
        NOT_APPLICABLE("not_applicable", "Для выбранных сервисов нет отдельных проверок DNS/TCP."),
    }

    enum class YoutubeQuality(val code: String, val title: Int, val text: String) {
        UNKNOWN("unknown", R.string.help_youtube_quality_unknown, "не указано"),
        DATA_SAVER("data_saver", R.string.help_youtube_quality_saver, "«Экономия трафика»"),
        OTHER("other", R.string.help_youtube_quality_other, "другой режим");

        fun forSymptom(symptom: YoutubeSymptom?): YoutubeQuality? = takeIf { symptom?.video == true }
    }

    enum class Playback(val code: String, val text: String) {
        SKIPPED("skipped", "Замер воспроизведения пропущен."),
        UNAVAILABLE("unavailable", "Данные замера воспроизведения недоступны."),
        NO_MATCHED_TRAFFIC("no_matched_traffic", "За время замера не найдено подходящего TCP-трафика YouTube."),
        TRAFFIC("observed", "В замере есть TCP-трафик YouTube."),
        CONNECTION_FAILURES("observed", "В замере есть сбои TCP-подключений YouTube."),
        DATA("observed", "В замере есть данные, полученные по TCP от YouTube."),
        DATA_AND_FAILURES("observed", "В замере есть полученные по TCP данные и сбои соединений YouTube."),
    }

    internal fun playbackResult(lines: List<String>): Playback {
        val state = lines.firstOrNull { it.startsWith("tun.youtube.tcp_state=") }?.substringAfter('=')
        val bytes = lines.firstOrNull { it.startsWith("tun.youtube.rx_bytes=") }?.substringAfter('=')?.toLongOrNull() ?: 0
        return when {
            state == null || state == "unavailable" -> Playback.UNAVAILABLE
            bytes > 0 && state in setOf("failed", "mixed") -> Playback.DATA_AND_FAILURES
            bytes > 0 -> Playback.DATA
            state == "failed" || state == "mixed" -> Playback.CONNECTION_FAILURES
            state == "connected" || state == "existing" -> Playback.TRAFFIC
            state == "unknown" -> Playback.NO_MATCHED_TRAFFIC
            else -> Playback.UNAVAILABLE
        }
    }

    data class Feed(
        val state: String,
        val sample: YoutubePlaybackSocket.FeedSample?,
        val probe: YoutubeFeedProbe.Result?,
        val sampleError: String? = null,
        val skip: Skip? = null,
    ) {
        enum class Skip(val text: String) {
            OFFLINE("физического подключения не было"),
            LOCAL("выбран локальный сбор"),
            QUICK("выбран короткий замер без открытия приложений"),
            WINDOW_UNAVAILABLE("данные окна замера недоступны"),
            BACKGROUND("SV Fixer был в фоне"),
        }

        fun lines(): List<String> = buildList {
            add(when (state) {
                "skipped" -> "Замер соединений API YouTube пропущен."
                "no_matched_traffic" -> "В окне замера прокси SV Fixer не распознал соединений с API YouTube по имени TLS."
                else -> if (sample == null) {
                    val reason = when (sampleError) {
                        "session_changed" -> "сессия VPN сменилась"
                        "vpn_off" -> "VPN был выключен"
                        "socket_unavailable" -> "нет канала счётчиков прокси"
                        "begin_failed" -> "не удалось отправить команду начала замера"
                        "end_failed" -> "не удалось отправить команду завершения замера"
                        "reply_unavailable" -> "прокси не вернул данные окна"
                        else -> null
                    }
                    "Данные замера соединений API YouTube недоступны${reason?.let { " — $it" }.orEmpty()}."
                } else {
                    "В окне замера прокси SV Fixer распознал соединения с API YouTube по имени TLS — " +
                        "всего ${sample.connections}, TCP подтверждён в ${sample.connected}, данные получены в ${sample.received}."
                }
            })
            if (sample != null && sample.connections > 0) {
                add("Первые ответы TLS — ServerHello ${sample.serverHello}, Alert ${sample.tlsAlert}.")
            }
            if (probe?.state == YoutubeFeedProbe.State.SKIPPED && skip != null) {
                add("Активная проверка API YouTube пропущена — ${skip.text}.")
            } else {
                probe?.let { add(it.description()) }
            }
        }
    }

    data class Summary(
        val services: List<HelpServiceSummary>,
        val start: NetworkFacts.HelpConnection,
        val checking: NetworkFacts.HelpConnection,
        val end: NetworkFacts.HelpConnection,
        val reproductionTimedOut: Boolean = false,
        val vpnInterrupted: Boolean = false,
        val reproductionNetworkLost: Boolean = false,
    ) {
        fun overviewLines(): List<String> = buildList {
            add("Выбрано: ${services.joinToString { it.title }}")
            add("Подключение: ${start.description()}")
            if (start.state != checking.state || start.transport != checking.transport) {
                add("Подключение перед активными проверками: ${checking.description()}")
            }
            if (checking.state != end.state || checking.transport != end.transport) {
                add("Подключение к концу сбора: ${end.description()}")
            }
            if (reproductionTimedOut) add("Окно для повтора сбоя завершилось по таймеру.")
            if (reproductionNetworkLost) add("Физическое подключение пропало во время замера.")
            if (vpnInterrupted) add("Сессия VPN изменилась или завершилась во время сбора.")
            add(ReportFormat.line("network.start.state", start.state.name.lowercase(Locale.ROOT)))
            add(ReportFormat.line("network.start.transport", start.transport))
            add(ReportFormat.line("network.check.state", checking.state.name.lowercase(Locale.ROOT)))
            add(ReportFormat.line("network.check.transport", checking.transport))
            add(ReportFormat.line("network.end.state", end.state.name.lowercase(Locale.ROOT)))
            add(ReportFormat.line("network.end.transport", end.transport))
            if (reproductionNetworkLost) {
                val playback = services.any {
                    it.service == DiagnosticService.YOUTUBE && it.guided && it.sampleSkip == null &&
                        it.youtube?.playback?.let { result -> result != Playback.SKIPPED } == true
                }
                val key = if (playback) "diagnostic.playback_network_lost" else "diagnostic.reproduction_network_lost"
                add(ReportFormat.line(key, true))
            }
        }

        fun serviceLines(hasComment: Boolean): List<String> = buildList {
            add("Сводка по сервисам")
            if (services.any { it.guided }) add("Фактическое открытие приложения и повтор сбоя требуют подтверждения пользователя.")
            if (services.any { it.hasObservedWindow }) {
                add("Нулевой счётчик означает, что замер не распознал трафик указанного типа. Часть трафика могла пройти вне измеряемого пути.")
            }
            services.forEach { addAll(it.lines(hasComment)) }
        }
    }

    data class Section(
        val connection: NetworkFacts.HelpConnection,
        val checks: Checks,
        val sampleSkip: String?,
        val playback: Playback?,
    )

    private fun NetworkFacts.HelpConnection.description(): String {
        val name = when (transport) {
            "wifi" -> "Wi-Fi"
            "cellular" -> "мобильная сеть"
            "ethernet" -> "Ethernet"
            else -> "другая сеть"
        }
        return when (state) {
            NetworkFacts.HelpNetworkState.VALIDATED -> "$name, Android подтвердил доступ к интернету."
            NetworkFacts.HelpNetworkState.UNVALIDATED -> "$name, Android не подтвердил доступ к интернету."
            NetworkFacts.HelpNetworkState.OFFLINE -> "нет подключения."
            NetworkFacts.HelpNetworkState.UNKNOWN -> "состояние сети определить не удалось."
        }
    }

    data class Draft(
        val services: Set<DiagnosticService>,
        val symptom: YoutubeSymptom?,
        val comment: String,
        val youtubeQuality: YoutubeQuality = YoutubeQuality.UNKNOWN,
    )

    fun readDraft(context: Context): Draft {
        val prefs = context.getSharedPreferences("help_report_draft", Context.MODE_PRIVATE)
        val names = prefs.getStringSet("services", emptySet()).orEmpty()
        return Draft(
            DiagnosticService.entries.filterTo(linkedSetOf()) { it.name in names },
            YoutubeSymptom.entries.find { it.name == prefs.getString("symptom", null) },
            prefs.getString("comment", null).orEmpty(),
            YoutubeQuality.entries.find { it.name == prefs.getString("youtube_quality", null) } ?: YoutubeQuality.UNKNOWN,
        )
    }

    fun saveDraft(context: Context, draft: Draft) {
        context.getSharedPreferences("help_report_draft", Context.MODE_PRIVATE).edit()
            .putStringSet("services", draft.services.map { it.name }.toSet())
            .putString("symptom", draft.symptom?.name)
            .putString("comment", draft.comment.take(COMMENT_LIMIT))
            .putString("youtube_quality", draft.youtubeQuality.name)
            .apply()
    }

    fun format(
        sections: List<Pair<String, String>>,
        comment: String,
        startupFailure: StartupFailure? = null,
        summary: Summary? = null,
    ): String = buildString {
        val note = comment.take(COMMENT_LIMIT).map { char ->
            when {
                char.isWhitespace() -> ' '
                char.isISOControl() || Character.getType(char) == Character.FORMAT.toInt() -> ' '
                else -> char
            }
        }.joinToString("").trim()
        appendLine("SV Fixer — отчёт о проблеме")
        if (summary != null) summary.overviewLines().forEach { appendLine(it) }
        else if (startupFailure == null) {
            appendLine("Проверки DNS/TCP выполняются вне VPN. Счётчики VPN отражают активность за время замера.")
            appendLine("Работу приложений и воспроизведение видео нужно проверять отдельно.")
        } else {
            appendLine("Подключение SV Fixer не установилось. Проверки сервисов пропущены.")
        }
        if (startupFailure != null) {
            if (summary != null) appendLine(when (startupFailure) {
                StartupFailure.FAILED -> "SV Fixer не запустился."
                StartupFailure.TIMEOUT -> "SV Fixer не успел запуститься."
                StartupFailure.PERMISSION_DENIED -> "Android не получил разрешение на VPN."
            })
            appendLine(ReportFormat.line("diagnostic.startup", startupFailure.code))
        }
        if (note.isNotEmpty()) {
            appendLine()
            appendLine("Комментарий пользователя")
            appendLine(note)
        }
        if (summary != null) {
            appendLine()
            summary.serviceLines(note.isNotEmpty()).forEach { appendLine(it) }
        }
        for ((service, report) in sections) {
            appendLine()
            appendLine("[$service]")
            appendLine(ReportFormat.render(report.lines()))
        }
    }

    @Synchronized
    fun read(context: Context): String? = try {
        file(context).readFully().toString(Charsets.UTF_8)
    } catch (_: IOException) {
        null
    }

    fun preview(report: String): String {
        val overview = report.lineSequence().drop(1).takeWhile { it.isNotBlank() }.filterNot(ReportFormat.LINE::matches)
        val youtube = report.lineSequence()
            .dropWhile { it != YOUTUBE_STATUS_HEADING }.drop(1)
            .takeWhile { it.startsWith(YOUTUBE_STATUS_INDENT) }
            .map { it.removePrefix(YOUTUBE_STATUS_INDENT) }
        return (overview + youtube).joinToString("\n")
    }

    @Synchronized
    fun save(context: Context, report: String) {
        val file = file(context)
        val bytes = report.toByteArray(Charsets.UTF_8)
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
        file.finishWrite(stream)
        // AtomicFile logs commit failures without throwing, so verify the stored bytes.
        if (!file.readFully().contentEquals(bytes)) throw IOException("Help report commit failed")
    }

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "pending-help-report.txt"))
}
