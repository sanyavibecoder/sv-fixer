package com.october.fixer

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** One credential-free HEAD using a recent TUN DNS address and the local SOCKS proxy. */
internal object YoutubeFeedProbe {
    const val HOST = "youtubei.googleapis.com"
    const val BUDGET_MS = 4_000L
    private const val HTTPS_PORT = 443

    enum class Stage(val key: String, val text: String) {
        PROXY("proxy", "подключение к локальному прокси"),
        TCP("tcp", "TCP-подключение через прокси"),
        TLS("tls", "рукопожатие TLS"),
        HTTP("http", "чтение HTTP-ответа"),
    }

    enum class State(val key: String, val text: String) {
        RESPONSE("http_response", "получен HTTP-ответ"),
        TIMEOUT("timeout", "истекло время ожидания"),
        FAILED("failed", "сбой соединения"),
        SOCKS_REJECTED("socks_rejected", "прокси вернул ошибку подключения"),
        SKIPPED("skipped", "пропущена"),
        NO_RECENT_DNS("skipped_no_recent_tun_dns", "пропущена без свежего IPv4 из DNS туннеля"),
        SAMPLE_UNAVAILABLE("skipped_sample_unavailable", "пропущена без завершённого замера API"),
        SESSION_CHANGED("session_changed", "сессия VPN изменилась"),
        NETWORK_CHANGED("network_changed", "физическая сеть изменилась"),
    }

    data class Result(
        val state: State,
        val stage: Stage? = null,
        val httpCode: Int? = null,
        val socksCode: Int? = null,
    ) {
        fun lines(): List<String> = buildList {
            add("probe.youtube_api.scope=sv_fixer_proxy")
            add("probe.youtube_api.method=https_head")
            add(ReportFormat.line("probe.youtube_api.host", HOST))
            add(ReportFormat.line("probe.youtube_api.state", state.key))
            stage?.let { add(ReportFormat.line("probe.youtube_api.stage", it.key)) }
            httpCode?.let { add(ReportFormat.line("probe.youtube_api.http", it)) }
            socksCode?.let { add(ReportFormat.line("probe.youtube_api.socks_reply", it)) }
        }

        fun description(): String {
            val detail = listOfNotNull(stage?.text, httpCode?.let { "HTTP $it" }, socksCode?.let { "код SOCKS $it" })
                .joinToString().takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
            return "Активная проверка API YouTube через локальный SOCKS (HEAD) после замера — ${state.text}$detail."
        }
    }

    fun collect(address: Inet4Address): Result = Socket(Proxy.NO_PROXY).use { raw ->
        val timedOut = AtomicBoolean()
        val timer = Executors.newSingleThreadScheduledExecutor()
        var stage = Stage.PROXY
        try {
            timer.schedule({
                timedOut.set(true)
                runCatching { raw.close() }
            }, BUDGET_MS, TimeUnit.MILLISECONDS)
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            raw.connect(InetSocketAddress(loopback, FixVpnService.SOCKS_PORT), BUDGET_MS.toInt())
            raw.soTimeout = BUDGET_MS.toInt()
            val output = raw.getOutputStream()
            val input = DataInputStream(raw.getInputStream())
            output.write(byteArrayOf(5, 1, 0))
            if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 0) return Result(State.FAILED, stage)

            stage = Stage.TCP
            output.write(byteArrayOf(5, 1, 0, 1) + address.address + byteArrayOf(1, 0xBB.toByte()))
            val reply = readSocksReply(input) ?: return Result(State.FAILED, stage)
            if (reply != 0) return Result(State.SOCKS_REJECTED, stage, socksCode = reply)

            stage = Stage.TLS
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(raw, HOST, HTTPS_PORT, true) as SSLSocket).use { tls ->
                tls.sslParameters = tls.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    serverNames = listOf(SNIHostName(HOST))
                }
                tls.startHandshake()
                stage = Stage.HTTP
                tls.outputStream.write("HEAD / HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                val status = readHttpStatus(tls.inputStream)
                if (status == null) Result(State.FAILED, stage) else Result(State.RESPONSE, stage, httpCode = status)
            }
        } catch (error: IOException) {
            Result(if (timedOut.get() || error is SocketTimeoutException) State.TIMEOUT else State.FAILED, stage)
        } catch (_: SecurityException) {
            Result(State.FAILED, stage)
        } finally {
            timer.shutdownNow()
        }
    }

    internal fun readSocksReply(input: DataInputStream): Int? {
        if (input.readUnsignedByte() != 5) return null
        val status = input.readUnsignedByte()
        if (status !in 0..8 || input.readUnsignedByte() != 0) return null
        val addressLength = when (input.readUnsignedByte()) {
            1 -> 4
            3 -> input.readUnsignedByte().takeIf { it > 0 } ?: return null
            4 -> 16
            else -> return null
        }
        input.readFully(ByteArray(addressLength + 2))
        return status
    }

    private val httpStatus = Regex("""HTTP/1\.[01] ([1-5][0-9]{2})(?: [\x20-\x7e]*)?""")

    internal fun readHttpStatus(input: InputStream): Int? {
        // Read only one bounded status line, retaining only the numeric code.
        val line = StringBuilder()
        repeat(256) {
            when (val read = input.read()) {
                '\r'.code -> return if (input.read() == '\n'.code) httpStatus.matchEntire(line)?.groupValues?.get(1)?.toInt() else null
                in 32..126 -> line.append(read.toChar())
                else -> return null
            }
        }
        return null
    }
}
