package dev.local.veil.platform

import com.sun.net.httpserver.HttpServer
import dev.local.veil.core.RedirectFailure
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Exercise HttpURLConnection itself. No connection leaves the loopback interface. */
class SubscriptionLoopbackTest {
    @Test
    fun redirectsCannotBypassTheDecision() = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val deviceHeaders = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val http = "http://127.0.0.1:${server.address.port}"
        val https = "https://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            seen.add(path)
            exchange.requestHeaders.getFirst("X-Hwid")?.let { deviceHeaders.add(it) }
            val location = when (path) {
                "/start" -> "/payload"
                "/next" -> "$https/forbidden"
                else -> null
            }
            if (location != null) {
                exchange.responseHeaders.add("Location", location)
                exchange.sendResponseHeaders(302, -1)
            } else {
                val body = "fixture".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        server.start()
        try {
            val prompts = mutableListOf<Pair<String, String>>()
            suspend fun load(path: String) = SubscriptionHttp.fetch(
                url = http + path, userAgent = "Test", hwid = "test-id",
                deviceOS = "Test", deviceModel = "Fixture", deviceVersion = "1",
                allowRedirect = { a, b -> prompts.add(a to b); false },
            )
            assertEquals("fixture", load("/start").getOrThrow().body)
            val failure = load("/next").exceptionOrNull() as RedirectFailure
            assertEquals(RedirectFailure.Reason.DENIED, failure.reason)
            assertEquals(listOf(http to https), prompts)
            assertEquals(listOf("/start", "/payload", "/next"), seen.toList())
            assertEquals(emptyList(), deviceHeaders.toList())
        } finally {
            server.stop(0)
        }
    }
}
