package com.october.fixer

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal object YoutubeTransportCheck {
    const val BUDGET_MS = 8_000L
    private const val IO_TIMEOUT_MS = 3_000
    private val endpoint = URL("https://www.youtube.com/")

    enum class Transport(val key: String, val title: String, val androidType: Int) {
        WIFI("wifi", "Wi-Fi", NetworkCapabilities.TRANSPORT_WIFI),
        CELLULAR("cellular", "Мобильная сеть (по данным Android)", NetworkCapabilities.TRANSPORT_CELLULAR),
    }

    enum class DataSaver(val code: String, val text: String) {
        OFF("off", "выключена"),
        ON("on", "включена"),
        WHITELISTED("on_app_exempt", "включена, SV Fixer в исключениях"),
        UNKNOWN("unknown", "состояние недоступно"),
    }

    enum class State(val code: String, val text: String) {
        MISSING("no_network", "активная сеть не видна приложению"),
        UNKNOWN("unavailable", "состояние сети определить не удалось"),
        NO_INTERNET_ROUTE("no_internet_route", "Android не предоставил маршрут в интернет"),
        SUSPENDED("suspended", "Android временно приостановил передачу данных"),
        RESTRICTED("restricted", "Android ограничил доступ к сети"),
        PROXY("proxy_route_unverified", "из-за прокси маршрут до YouTube по этой сети не подтверждён"),
        SKIPPED_LOCAL("skipped_local", "сетевой запрос пропущен при локальном сборе"),
        SKIPPED_BACKGROUND("skipped_background", "сетевой запрос пропущен в фоне"),
        LOST("network_lost", "сеть пропала во время проверки"),
        DNS_FAILED("dns_failed", "не удалось разрешить адрес через DNS"),
        TLS_FAILED("tls_failed", "не удалось установить защищённое HTTPS-соединение"),
        IO_FAILED("connection_failed", "сбой соединения с YouTube"),
        TIMEOUT("timeout", "YouTube не ответил за время проверки"),
        REACHABLE("reachable", "сайт YouTube ответил"),
        HTTP_RESPONSE("http_response", "получен ответ HTTPS, доступ не подтверждён"),
    }

    data class Result(val state: State, val metered: Boolean? = null, val httpCode: Int? = null) {
        fun description(transport: Transport): String = buildString {
            append("${transport.title} — ${state.text}")
            httpCode?.let { append(" (HTTP $it)") }
            if (metered == true) append(", лимитное подключение")
            append('.')
        }

        fun lines(transport: Transport): List<String> = buildList {
            val prefix = "youtube.probe.${transport.key}"
            add(ReportFormat.line("$prefix.state", state.code))
            add(ReportFormat.line("$prefix.metered", metered ?: "unknown"))
            httpCode?.let { add(ReportFormat.line("$prefix.http", it)) }
        }
    }

    data class Report(val wifi: Result, val cellular: Result, val dataSaver: DataSaver) {
        fun lines(): List<String> = listOf(
            "YouTube — проверка сайта вне туннеля SV Fixer по сетям, которые видит Android, без загрузки видео.",
            wifi.description(Transport.WIFI),
            cellular.description(Transport.CELLULAR),
            "Экономия трафика Android — ${dataSaver.text}.",
            "youtube.probe.mode=low_data",
            "youtube.probe.method=https_head",
            "youtube.probe.scope=outside_vpn",
            ReportFormat.line("youtube.android_data_saver", dataSaver.code),
        ) + wifi.lines(Transport.WIFI) + cellular.lines(Transport.CELLULAR)
    }

    fun dataSaver(connectivity: ConnectivityManager): DataSaver = when (runCatching { connectivity.restrictBackgroundStatus }.getOrNull()) {
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED -> DataSaver.OFF
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> DataSaver.ON
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> DataSaver.WHITELISTED
        else -> DataSaver.UNKNOWN
    }

    // Constructing the selected network's URLConnection reads its effective proxy without making a request.
    fun hasHttpProxy(connectivity: ConnectivityManager, network: Network): Boolean =
        connectivity.getLinkProperties(network)?.httpProxy != null ||
            (network.openConnection(endpoint) as HttpsURLConnection).usingProxy()

    private data class Route(val network: Network, val caps: NetworkCapabilities) {
        val metered get() = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val validated get() = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        fun preflight(blocked: Boolean?) = preflight(
            blocked,
            unrestricted = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
            internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            notSuspended = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
        )
    }

    // Android may omit passive callbacks for a secondary network that is already up.
    // In the foreground the normal Network socket still enforces Android's network policy.
    internal fun preflight(blocked: Boolean?, unrestricted: Boolean, internet: Boolean, notSuspended: Boolean): State? = when {
        blocked == true || !unrestricted -> State.RESTRICTED
        !internet -> State.NO_INTERNET_ROUTE
        !notSuspended -> State.SUSPENDED
        else -> null
    }

    private fun NetworkCapabilities.matches(transport: Transport): Boolean =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !hasTransport(NetworkCapabilities.TRANSPORT_VPN) && hasTransport(transport.androidType) &&
            Transport.entries.none { it != transport && hasTransport(it.androidType) }

    @Suppress("DEPRECATION") // activeNetwork alone omits secondary physical networks.
    fun collect(
        connectivity: ConnectivityManager,
        localOnly: Boolean,
        foreground: () -> Boolean,
        blocked: (Network) -> Boolean?,
    ): Report {
        val saver = dataSaver(connectivity)
        val snapshot = runCatching { connectivity.allNetworks.map { it to connectivity.getNetworkCapabilities(it) } }.getOrNull()
        val results = mutableMapOf<Transport, Result>()
        val probes = Transport.entries.mapNotNull { transport ->
            val best = snapshot.orEmpty().mapNotNull { (network, caps) ->
                caps?.takeIf { it.matches(transport) }?.let {
                    val route = Route(network, it)
                    route to route.preflight(blocked(network))
                }
            }.maxWithOrNull(compareBy<Pair<Route, State?>> { it.second == null }.thenBy { it.first.validated })
            val route = best?.first
            val state = when {
                route == null && (snapshot == null || snapshot.any { it.second == null }) -> State.UNKNOWN
                route == null -> State.MISSING
                localOnly -> State.SKIPPED_LOCAL
                !foreground() -> State.SKIPPED_BACKGROUND
                else -> best.second
            }
            if (state != null) results[transport] = Result(state, route?.metered)
            if (route != null && state == null) Probe(transport, route, connectivity, foreground, blocked) else null
        }
        if (probes.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(probes.size)
            try {
                val futures = pool.invokeAll(probes, BUDGET_MS, TimeUnit.MILLISECONDS)
                for ((probe, future) in probes.zip(futures)) {
                    results[probe.transport] = if (future.isCancelled) probe.result(State.TIMEOUT) else future.get()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                for (probe in probes) results[probe.transport] = Result(State.SKIPPED_BACKGROUND, probe.route.metered)
            } finally {
                probes.forEach(Probe::close)
                pool.shutdownNow()
            }
        }
        return Report(results.getValue(Transport.WIFI), results.getValue(Transport.CELLULAR), saver)
    }

    internal fun httpResult(code: Int): Pair<State, Int?> = when (code) {
        in 200..299 -> State.REACHABLE to code
        in 100..599 -> State.HTTP_RESPONSE to code
        else -> State.IO_FAILED to null
    }

    private class Probe(
        val transport: Transport,
        val route: Route,
        private val connectivity: ConnectivityManager,
        private val foreground: () -> Boolean,
        private val blocked: (Network) -> Boolean?,
    ) : Callable<Result> {
        private val connection = AtomicReference<HttpsURLConnection?>()

        override fun call(): Result {
            return try {
                unavailable()?.let { return Result(it, route.metered) }
                // The platform HTTP client uses the selected Network for DNS and sockets.
                val http = (route.network.openConnection(endpoint) as HttpsURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = IO_TIMEOUT_MS
                    readTimeout = IO_TIMEOUT_MS
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Connection", "close")
                }
                connection.set(http)
                unavailable()?.let { return Result(it, route.metered) }
                if (http.usingProxy()) return Result(State.PROXY, route.metered)
                http.connect()
                unavailable()?.let { return Result(it, route.metered) }
                val status = http.responseCode
                if (http.usingProxy()) return Result(State.PROXY, route.metered)
                val (state, code) = httpResult(status)
                if (code != null) Result(state, route.metered, code) else result(state)
            } catch (_: SecurityException) {
                result(State.RESTRICTED)
            } catch (error: IOException) {
                val permissionDenied = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<ErrnoException>()
                    .any { it.errno == OsConstants.EACCES || it.errno == OsConstants.EPERM }
                result(when {
                    permissionDenied -> State.RESTRICTED
                    error is UnknownHostException -> State.DNS_FAILED
                    error is SSLException -> State.TLS_FAILED
                    error is SocketTimeoutException -> State.TIMEOUT
                    else -> State.IO_FAILED
                })
            } catch (_: RuntimeException) {
                result(State.UNKNOWN)
            } finally {
                close()
            }
        }

        fun result(state: State) = Result(unavailable() ?: state, route.metered)

        private fun unavailable(): State? {
            if (Thread.currentThread().isInterrupted || !foreground()) return State.SKIPPED_BACKGROUND
            return try {
                val caps = connectivity.getNetworkCapabilities(route.network)
                if (caps == null || !caps.matches(transport)) return State.LOST
                Route(route.network, caps).preflight(blocked(route.network))
                    ?: State.PROXY.takeIf { connectivity.getLinkProperties(route.network)?.httpProxy != null }
            } catch (_: SecurityException) {
                State.RESTRICTED
            } catch (_: RuntimeException) {
                State.UNKNOWN
            }
        }

        fun close() {
            connection.getAndSet(null)?.disconnect()
        }
    }
}
