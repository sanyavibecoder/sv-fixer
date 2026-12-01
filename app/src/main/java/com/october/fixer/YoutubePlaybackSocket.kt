package com.october.fixer

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/** Private datagrams carry short-lived DNS hints to byedpi and return aggregate YouTube measurements. */
internal class YoutubePlaybackSocket(private val proxyPath: File) : Closeable {
    private val localPath = File(proxyPath.parentFile, "playback-app.sock")
    private val connectionLock = Any()
    @Volatile private var connected: LocalSocket? = null
    private var closed = false
    private val nextId = AtomicLong()

    fun remember(addresses: List<InetAddress>, ttlMs: Long) {
        if (addresses.isEmpty()) return
        val message = packet(5 + addresses.size * 16).put('D'.code.toByte()).putInt(ttlMs.toInt())
        for (address in addresses) {
            val bytes = address.address
            if (bytes.size == 4) message.putLong(0).putShort(0).putShort((-1).toShort())
            message.put(bytes)
        }
        send(message.array())
    }

    fun begin(): Long? = nextId.incrementAndGet().takeIf { command('B', it) }
    fun end(id: Long): Boolean = command('E', id)
    fun cancel(id: Long) { command('C', id) }
    fun beginFeed(): Long? = nextId.incrementAndGet().takeIf { command('F', it) }
    fun endFeed(id: Long): Boolean = command('G', id)
    fun cancelFeed(id: Long) { command('X', id) }

    private fun command(code: Char, id: Long): Boolean =
        send(packet(9).put(code.code.toByte()).putLong(id).array())

    private fun send(bytes: ByteArray): Boolean {
        val socket = socket() ?: return false
        return try {
            Os.write(socket.fileDescriptor, bytes, 0, bytes.size) == bytes.size
        } catch (_: Exception) {
            false
        }
    }

    fun result(id: Long): List<String> = readResult { bytes, count -> decode(id, bytes, count) } ?: unavailable

    fun feedResult(id: Long): FeedSample? = readResult { bytes, count -> decodeFeed(id, bytes, count) }

    @Synchronized
    private fun <T> readResult(decode: (ByteArray, Int) -> T?): T? {
        val bytes = ByteArray((HEADER_LONGS + HISTORY_SECONDS) * Long.SIZE_BYTES + 1)
        val socket = connected ?: return null
        try {
            val ready = arrayOf(StructPollfd().also {
                it.fd = socket.fileDescriptor
                it.events = OsConstants.POLLIN.toShort()
            })
            repeat(3) {
                if (Os.poll(ready, 300) == 0) return null
                val count = Os.read(socket.fileDescriptor, bytes, 0, bytes.size)
                decode(bytes, count)?.let { return it }
            }
        } catch (_: Exception) {
            // The subprocess can stop or an optional diagnostic datagram can be dropped.
        }
        return null
    }

    override fun close() {
        synchronized(connectionLock) {
            closed = true
            try { connected?.close() } catch (_: Exception) {}
            connected = null
            localPath.delete()
        }
    }

    private fun socket(): LocalSocket? {
        return connected ?: synchronized(connectionLock) {
            if (closed) return null
            connected?.let { return it }
            // The subprocess can still be starting when the VPN service creates this session.
            if (!proxyPath.exists()) return null
            localPath.delete()
            val socket = LocalSocket(LocalSocket.SOCKET_DGRAM)
            try {
                socket.bind(LocalSocketAddress(localPath.path, LocalSocketAddress.Namespace.FILESYSTEM))
                socket.connect(LocalSocketAddress(proxyPath.path, LocalSocketAddress.Namespace.FILESYSTEM))
                val flags = Os.fcntlInt(socket.fileDescriptor, OsConstants.F_GETFL, 0)
                Os.fcntlInt(socket.fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                connected = socket
                socket
            } catch (_: Exception) {
                try { socket.close() } catch (_: Exception) {}
                localPath.delete()
                null
            }
        }
    }

    data class FeedSample(
        val duration: Long,
        val connections: Long,
        val existing: Long,
        val connected: Long,
        val received: Long,
        val serverHello: Long,
        val tlsAlert: Long,
        val zeroRxClosed: Long,
        val bytes: Long,
    ) {
        val state get() = if (connections > 0) "observed" else "no_matched_traffic"

        fun lines(): List<String> = listOf(
            ReportFormat.line("tun.youtube.api.state", state),
            ReportFormat.line("tun.youtube.api.window_ms", duration),
            ReportFormat.line("tun.youtube.api.connections", connections),
            ReportFormat.line("tun.youtube.api.existing", existing),
            ReportFormat.line("tun.youtube.api.tcp_connected", connected),
            ReportFormat.line("tun.youtube.api.rx_connections", received),
            ReportFormat.line("tun.youtube.api.tls_server_hello", serverHello),
            ReportFormat.line("tun.youtube.api.tls_alert", tlsAlert),
            ReportFormat.line("tun.youtube.api.zero_rx_closed", zeroRxClosed),
            ReportFormat.line("tun.youtube.api.rx_bytes", bytes),
        )
    }

    companion object {
        private const val HEADER_LONGS = 10
        private const val FEED_LONGS = 10
        private const val HISTORY_SECONDS = 60
        val unavailable = listOf("tun.youtube.tcp_state=unavailable")

        private fun packet(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

        internal fun decodeFeed(id: Long, bytes: ByteArray, count: Int): FeedSample? {
            if (count != FEED_LONGS * Long.SIZE_BYTES || count > bytes.size) return null
            val input = ByteBuffer.wrap(bytes, 0, count).order(ByteOrder.LITTLE_ENDIAN)
            if (id <= 0 || input.long != id) return null
            val duration = input.long
            val connections = input.long
            val existing = input.long
            val connected = input.long
            val received = input.long
            val serverHello = input.long
            val tlsAlert = input.long
            val zeroRxClosed = input.long
            val total = input.long
            if (duration < 0 || connections < 0 || existing !in 0..connections || connected !in 0..connections ||
                received !in 0..connected || serverHello !in 0..received || tlsAlert !in 0..(received - serverHello) ||
                zeroRxClosed !in 0..(connections - received) || total < received || (received == 0L) != (total == 0L)
            ) return null
            return FeedSample(duration, connections, existing, connected, received, serverHello, tlsAlert, zeroRxClosed, total)
        }

        /** The native reply is a fixed little-endian header followed by at most 60 rates. */
        internal fun decode(id: Long, bytes: ByteArray, count: Int): List<String>? {
            if (count !in HEADER_LONGS * 8..minOf(bytes.size, (HEADER_LONGS + HISTORY_SECONDS) * 8) ||
                count % 8 != 0
            ) return null
            val input = ByteBuffer.wrap(bytes, 0, count).order(ByteOrder.LITTLE_ENDIAN)
            if (input.long != id) return null
            val duration = input.long
            val okDns = input.long
            val okSni = input.long
            val failedDns = input.long
            val failedSni = input.long
            val existing = input.long
            val total = input.long
            val offset = input.long
            // Zero denotes no payload. Otherwise, a millisecond offset plus one.
            val last = input.long
            if (listOf(duration, okDns, okSni, failedDns, failedSni, existing, total, offset).any { it < 0 }) return null
            if (last !in 0..duration || (last == 0L) != (total == 0L)) return null
            val seconds = duration / 1000 + if (duration % 1000 == 0L) 0 else 1
            val rates = List(input.remaining() / 8) { input.long }
            if (offset != (seconds - HISTORY_SECONDS).coerceAtLeast(0) ||
                rates.size.toLong() != seconds - offset || rates.any { it < 0 }
            ) return null
            val ok = okDns > 0 || okSni > 0
            val failed = failedDns > 0 || failedSni > 0
            return buildList {
                add(ReportFormat.line("tun.youtube.tcp_state", when {
                    ok && failed -> "mixed"
                    ok -> "connected"
                    failed -> "failed"
                    existing > 0 -> "existing"
                    else -> "unknown"
                }))
                add(ReportFormat.line("tun.youtube.tcp_ok", "sni:$okSni dns:$okDns"))
                add(ReportFormat.line("tun.youtube.tcp_failed", "sni:$failedSni dns:$failedDns"))
                add(ReportFormat.line("tun.youtube.tcp_existing", existing))
                add(ReportFormat.line("tun.youtube.rx_window_ms", duration))
                add(ReportFormat.line("tun.youtube.rx_bytes", total))
                add(ReportFormat.line("tun.youtube.rx_last_ms", (last - 1).takeIf { last > 0 }))
                rates.chunked(8).forEachIndexed { index, chunk ->
                    val values = chunk.joinToString(",") { it.coerceAtMost(9_999_999_999L).toString() }
                    add(ReportFormat.line("tun.youtube.rx_bps.${offset + index * 8}", values))
                }
            }
        }
    }
}
