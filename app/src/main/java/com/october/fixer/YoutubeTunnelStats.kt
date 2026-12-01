package com.october.fixer

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder

/** Counts packets from one TUN session. Only fixed categories reach the report. */
internal class YoutubeTunnelStats(
    internal val playback: YoutubePlaybackSocket? = null,
    internal val dnsNetwork: () -> DnsNetwork? = { null },
) {
    enum class Target(val key: String) {
        API("api"), VIDEO("video"), WEB("web"), IMAGES("images");

        val dnsBucket = "youtube_$key"
    }

    enum class Type(val key: String) { A("a"), AAAA("aaaa"), HTTPS("https") }

    private class Dns {
        val queries = LongAdder()
        val answers = LongAdder()
        val empty = LongAdder()
        val errors = LongAdder()

        fun snapshot() = DnsReading(queries.sum(), answers.sum(), empty.sum(), errors.sum())
    }

    data class DnsReading(val queries: Long, val answers: Long, val empty: Long, val errors: Long) {
        fun format(before: DnsReading?) = listOf(
            queries - (before?.queries ?: 0), answers - (before?.answers ?: 0),
            empty - (before?.empty ?: 0), errors - (before?.errors ?: 0),
        ).joinToString("/") { it.coerceIn(0, 999_999).toString() }
    }

    data class Snapshot(val dns: List<List<DnsReading>>, val lastDns: Long, val drops: Long, val lastDrop: Long) {
        fun lines(now: Long, before: Snapshot? = null): List<String> = buildList {
            for (target in Target.entries) {
                val value = Type.entries.joinToString(" ") { type ->
                    val reading = dns[target.ordinal][type.ordinal]
                    "${type.key}:${reading.format(before?.dns?.get(target.ordinal)?.get(type.ordinal))}"
                }
                add(ReportFormat.line("tun.youtube.dns.${target.key}", value))
            }
            val sawQuery = dns.withIndex().any { (i, types) ->
                types.withIndex().any { (j, reading) -> reading.queries > (before?.dns?.get(i)?.get(j)?.queries ?: 0) }
            }
            val newDrops = (drops - (before?.drops ?: 0)).coerceAtLeast(0)
            add(ReportFormat.line("tun.youtube.dns_age_s", age(now, lastDns.takeIf { sawQuery } ?: -1)))
            add(ReportFormat.line("tun.youtube.udp443_drop", newDrops))
            add(ReportFormat.line("tun.youtube.udp443_drop_age_s", age(now, lastDrop.takeIf { newDrops > 0 } ?: -1)))
        }
    }

    private val dns = Array(Target.entries.size) { Array(Type.entries.size) { Dns() } }
    private val lastDns = AtomicLong(-1)
    private val udp443Drops = LongAdder()
    private val lastUdp443Drop = AtomicLong(-1)

    fun query(target: Target, type: Type, at: Long) {
        dns[target.ordinal][type.ordinal].queries.increment()
        lastDns.accumulateAndGet(at, ::maxOf)
    }

    fun reply(target: Target, type: Type, code: Int, answers: Int) {
        val row = dns[target.ordinal][type.ordinal]
        when {
            code != 0 -> row.errors.increment()
            answers == 0 -> row.empty.increment()
            else -> row.answers.increment()
        }
    }

    fun dropYoutubeUdp443(at: Long) {
        udp443Drops.increment()
        lastUdp443Drop.set(at)
    }

    fun snapshot() = Snapshot(dns.map { types -> types.map { it.snapshot() } }, lastDns.get(), udp443Drops.sum(), lastUdp443Drop.get())

    fun lines(now: Long, running: Boolean): List<String> =
        listOf(ReportFormat.line("tun.youtube.session", if (running) "current" else "last")) + snapshot().lines(now)

    companion object {
        private fun age(now: Long, at: Long): String = if (at < 0) "none" else ((now - at).coerceAtLeast(0) / 1000).toString()

        fun target(host: String): Target? = when {
            host.isIn(YoutubeFeedProbe.HOST) || host.isIn("youtube.googleapis.com") ||
                host.isIn("youtubei.youtube.com") -> Target.API
            host.isIn("googlevideo.com") -> Target.VIDEO
            host.isIn("ytimg.com") || host == "yt3.ggpht.com" || host == "yt3.googleusercontent.com" -> Target.IMAGES
            host.isIn("youtube.com") || host.isIn("youtu.be") -> Target.WEB
            else -> null
        }

        fun type(value: Int): Type? = when (value) {
            1 -> Type.A
            28 -> Type.AAAA
            65 -> Type.HTTPS
            else -> null
        }

        private fun String.isIn(domain: String) =
            this == domain || (length > domain.length && this[length - domain.length - 1] == '.' && endsWith(domain))
    }
}
