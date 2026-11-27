package net.kigawa.vorelis.worker

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Local stand-in for a webhook endpoint (loopback only, never an external service). */
class TestWebhookReceiver(@Volatile var status: Int = 204) : AutoCloseable {
    class Received(val headers: Map<String, String>, val body: String)

    val requests = CopyOnWriteArrayList<Received>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/hook") { exchange ->
            val body = exchange.requestBody.readAllBytes().decodeToString()
            requests += Received(exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        start()
    }

    val url: String get() = "http://localhost:${server.address.port}/hook"

    override fun close() = server.stop(0)
}
