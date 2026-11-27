package net.kigawa.vorelis.metrics

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** Settings shared by the worker and the bot. The endpoint is off unless VORELIS_METRICS_TOKEN is set. */
class MetricsServerConfig(val token: String, val port: Int) {
    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): MetricsServerConfig? {
            val token = env["VORELIS_METRICS_TOKEN"]?.takeIf { it.isNotBlank() } ?: return null
            val port = env["VORELIS_METRICS_PORT"]?.let {
                requireNotNull(it.toIntOrNull()?.takeIf { port -> port in 1..65535 }) { "Invalid VORELIS_METRICS_PORT" }
            } ?: 9101
            return MetricsServerConfig(token, port)
        }
    }
}

/** Serves GET /metrics for pull-based scraping by apps that have no other HTTP server. */
class MetricsServer(
    private val registry: PrometheusMeterRegistry,
    private val token: String,
    port: Int,
) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(port), 0)
    private val executor = Executors.newFixedThreadPool(2) { Thread(it, "vorelis-metrics").apply { isDaemon = true } }
    val port: Int get() = server.address.port

    init {
        server.executor = executor
        server.createContext("/metrics") { exchange -> exchange.use(::handle) }
        server.start()
    }

    private fun handle(exchange: HttpExchange) {
        if (exchange.requestURI.path != "/metrics" || exchange.requestMethod != "GET") {
            exchange.reply(404, "")
            return
        }
        val headers = exchange.requestHeaders
        if (!isAuthorizedMetricsRequest(token, headers.getFirst("Authorization"), headers.getFirst("X-Metrics-Token"))) {
            exchange.responseHeaders.add("WWW-Authenticate", "Bearer")
            exchange.reply(401, "")
            return
        }
        exchange.reply(200, registry.scrape())
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.encodeToByteArray()
        responseHeaders.add("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
        responseHeaders.add("Cache-Control", "no-store")
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}
