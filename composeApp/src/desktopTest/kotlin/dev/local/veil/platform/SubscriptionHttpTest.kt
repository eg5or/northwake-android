package dev.local.veil.platform

import dev.local.veil.core.RedirectFailure
import dev.local.veil.core.RedirectFailure.Reason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class SubscriptionHttpTest {
    private class Reply(
        val code: Int = 200,
        val destination: String? = null,
        val declared: Long = -1,
        val body: () -> InputStream = { "payload".byteInputStream() },
    )

    private class Stub(url: URL, private val reply: Reply) : HttpURLConnection(url) {
        var closed = false
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = reply.code
        override fun getContentLengthLong() = reply.declared
        override fun getInputStream() = reply.body()
        override fun getHeaderField(name: String?): String? = when (name) {
            "Location" -> reply.destination
            "profile-title" -> "base64:Tm9ydGh3YWtl"
            "subscription-userinfo" -> "download=7; upload=2"
            else -> null
        }
    }

    private val requests = mutableListOf<Stub>()
    private val approvals = mutableListOf<Pair<String, String>>()

    private suspend fun fetch(
        vararg replies: Reply,
        url: String = "https://a.invalid/s/private?token=hidden",
        allow: suspend () -> Boolean = { false },
    ): Result<SubscriptionFetch> {
        requests.clear()
        approvals.clear()
        return SubscriptionHttp.fetch(
            url, "PrivateAgent", "device-id", "device-os", "device-model", "os-version",
            allowRedirect = { source, destination ->
                assertTrue(requests.last().closed)
                approvals += source to destination
                allow()
            },
            open = { target ->
                val reply = replies.getOrNull(requests.size) ?: fail("Unexpected request")
                Stub(target, reply).also { requests.add(it) }
            },
        )
    }

    private fun Result<SubscriptionFetch>.assertRefused(reason: Reason) {
        assertEquals(reason, assertIs<RedirectFailure>(exceptionOrNull()).reason)
        assertTrue(requests.all { it.closed })
    }

    private fun assertAnonymous(request: Stub) {
        assertEquals("Northwake", request.getRequestProperty("User-Agent"))
        for (key in listOf("X-Hwid", "X-Device-OS", "X-Device-Model", "X-Ver-OS")) {
            assertNull(request.getRequestProperty(key))
        }
    }

    @Test
    fun originsAreAsciiAndExcludePrivateParts() {
        assertEquals("https://a.invalid", subscriptionOrigin("HTTPS://A.Invalid:443/private?q#fragment"))
        assertEquals("http://a.invalid", subscriptionOrigin("http://a.invalid:80"))
        assertEquals("https://xn--bcher-kva.invalid:8443", subscriptionOrigin("https://bücher.invalid:8443/x"))
        assertEquals("https://[2001:db8::1]", subscriptionOrigin("https://[2001:DB8::1]:443/q"))
        assertEquals("https://[2001:db8::1]", subscriptionOrigin("https://[2001:0DB8:0:0:0:0:0:1]/q"))
        assertEquals("https://[::ffff:c000:201]", subscriptionOrigin("https://[::ffff:192.0.2.1]/"))
        assertEquals("https://[::1]:8443", subscriptionOrigin("https://[::1]:8443"))
        for (url in listOf("file:///p", "https:///p", "https://a:p@b.invalid",
            "https://a.invalid:0", "https://a.invalid:65536", "https://a.invalid:+443",
            "https://a.invalid:", "https://a.invalid%2fb.invalid", "https://[::1%25scope]/")) {
            assertNull(subscriptionOrigin(url))
        }
    }

    @Test
    fun sameOriginPreservesOnlyExplicitHeadersAndMetadata() = runBlocking {
        val result = fetch(Reply(301, "item%2Fx"), Reply(303, "?key=one%2Ftwo"), Reply()).getOrThrow()
        assertTrue(approvals.isEmpty())
        assertEquals("https://a.invalid/s/item%2Fx?key=one%2Ftwo", requests.last().url.toString())
        for (request in requests) {
            assertTrue(request.closed)
            assertFalse(request.instanceFollowRedirects)
            assertFalse(request.useCaches)
            assertTrue(request.getRequestProperty("Cache-Control").contains("no-store"))
            assertTrue(request.connectTimeout > 0 && request.readTimeout > 0)
            assertEquals("PrivateAgent", request.getRequestProperty("User-Agent"))
            assertEquals("device-id", request.getRequestProperty("X-Hwid"))
            assertEquals("device-model", request.getRequestProperty("X-Device-Model"))
        }
        assertEquals("payload", result.body)
        assertEquals("Northwake", result.title)
        assertEquals(7L, result.usage?.download)
    }

    @Test
    fun denialStopsBeforeOpeningDestination() = runBlocking {
        fetch(Reply(307, "//a.invalid:8443/private?token=hidden")).assertRefused(Reason.DENIED)
        assertEquals(listOf("https://a.invalid" to "https://a.invalid:8443"), approvals)
        assertEquals(1, requests.size)
    }

    @Test
    fun permissionsUseOriginalOriginAndHeadersNeverReturn() = runBlocking {
        fetch(
            Reply(302, "https://b.invalid/private"),
            Reply(301, "/other"),
            Reply(308, "https://b.invalid:8443/other"),
            Reply(307, "https://a.invalid/private"),
            Reply(),
        ) { true }.getOrThrow()
        assertEquals(listOf(
            "https://a.invalid" to "https://b.invalid",
            "https://a.invalid" to "https://b.invalid",
            "https://a.invalid" to "https://b.invalid:8443",
        ), approvals)
        assertEquals(5, requests.size)
        requests.drop(1).forEach(::assertAnonymous)
    }

    @Test
    fun plainHttpNeverGetsIdentifiersAndCrossOriginMustUseHttps() = runBlocking {
        fetch(Reply(301, "/same"), Reply(302, "https://a.invalid/path"), Reply(),
            url = "http://a.invalid/path") { true }.getOrThrow()
        assertEquals(listOf("http://a.invalid" to "https://a.invalid"), approvals)
        requests.forEach(::assertAnonymous)
        fetch(Reply(301, "http://b.invalid"), url = "http://a.invalid").assertRefused(Reason.UNSAFE)
        for (invalid in listOf(null, "", "http://a.invalid", "http://b.invalid",
            "ftp://b.invalid", "https://user@b.invalid", "https://x.invalid:99999")) {
            fetch(Reply(302, invalid)).assertRefused(Reason.UNSAFE)
            assertTrue(approvals.isEmpty())
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun fiveRedirectsAllowedButSixthRejected() = runBlocking {
        val redirects = Array(5) { Reply(302, "/next") }
        assertEquals("payload", fetch(*redirects, Reply()).getOrThrow().body)
        fetch(*redirects, Reply(302, "https://b.invalid")).assertRefused(Reason.TOO_MANY)
        assertTrue(approvals.isEmpty())
        assertEquals(6, requests.size)
    }

    @Test
    fun cancellationBeforeNextRequestAndAfterBodyIsObserved() = runBlocking {
        assertFailsWith<CancellationException> {
            fetch(Reply(302, "https://b.invalid")) { throw CancellationException() }
        }
        assertEquals(1, requests.size)
        val pending = launch {
            fetch(Reply(302, "https://b.invalid")) {
                currentCoroutineContext().cancel()
                true
            }
            fail("Cancellation must propagate")
        }
        pending.join()
        assertTrue(pending.isCancelled)
        assertEquals(1, requests.size)
        val receiving = launch {
            val context = currentCoroutineContext()
            fetch(Reply { object : InputStream() {
                override fun read(): Int {
                    context.cancel()
                    return -1
                }
            } })
            fail("Cancellation must propagate")
        }
        receiving.join()
        assertTrue(receiving.isCancelled)
        assertTrue(requests.single().closed)
    }

    @Test
    fun declaredAndStreamedLimitsAndSanitizedErrors() = runBlocking {
        val excess = 16 * 1024 * 1024 + 1
        val declared = fetch(Reply(declared = excess.toLong()) { fail("Body must not be opened") })
        assertTrue(declared.isFailure)
        val streamed = fetch(Reply { ByteArray(excess).inputStream() })
        assertTrue(streamed.isFailure)
        assertEquals(declared.exceptionOrNull()?.message, streamed.exceptionOrNull()?.message)
        assertTrue(fetch(Reply(503)).exceptionOrNull()?.message.orEmpty().contains("503"))
        val failure = fetch(Reply { throw IOException("https://a.invalid/private?token=hidden") })
        assertTrue(failure.isFailure)
        assertFalse(failure.exceptionOrNull().toString().contains("hidden"))
        assertNull(failure.exceptionOrNull()?.cause)
        assertTrue(requests.single().closed)
    }
}
