package dev.local.veil.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SubscriptionRedirectTest {
    private val from = "https://panel.invalid"
    private val url = "$from/profile?fixture=one"
    private val target = "https://cdn.invalid:8443"

    @Test
    fun automaticRefreshPausesWithoutPrompting() = runBlocking {
        val request = SubscriptionRedirect(url, listOf("https://cdn.invalid"), automatic = true)
        assertFalse(request.allow(from, target, { true }) { _, _ -> error("no prompt on startup") })
        assertTrue(request.needsReview)
        assertEquals(listOf("https://cdn.invalid"), request.decisions())
    }

    @Test
    fun grantsAreStagedForOneSubscriptionOnly() = runBlocking {
        val first = Subscription(url)
        val second = Subscription("$from/profile?fixture=two")
        val request = SubscriptionRedirect(first.url, first.approvedOrigins, automatic = false)
        val seen = mutableListOf<String>()
        repeat(2) {
            assertTrue(request.allow(from, target, { true }) { a, b -> seen.addAll(listOf(a, b)); true })
        }
        assertEquals(listOf(from, target), seen)
        assertTrue(first.approvedOrigins.isEmpty())
        val changed = first.copy(approvedOrigins = request.decisions())
        val stored = Json.encodeToString(Subscription.serializer(), changed)
        val restored = Json.decodeFromString(Subscription.serializer(), stored)
        assertEquals(listOf(target), restored.approvedOrigins)
        val refresh = SubscriptionRedirect(url, restored.approvedOrigins, automatic = true)
        assertTrue(refresh.allow(from, target, { true }) { _, _ -> false })
        val other = SubscriptionRedirect(second.url, second.approvedOrigins, automatic = true)
        assertFalse(other.allow(from, target, { true }) { _, _ -> error("no prompt") })
    }

    @Test
    fun malformedOrObsoleteDecisionsNeverAuthorizeRequests() = runBlocking {
        val unsafe = listOf("http://cdn.invalid", "$target/", "$target?secret", "$target#sample",
                            "https://name@cdn.invalid", "https://cdn.invalid:443", from)
        val request = SubscriptionRedirect(url, unsafe + target + target, automatic = false)
        assertEquals(listOf(target), request.decisions())
        for (bad in unsafe) assertFalse(request.allow(from, bad, { true }) { _, _ -> true })
        assertFalse(request.allow(from, target, { false }) { _, _ -> true })
        assertFalse(request.allow("https://different.invalid", target, { true }) { _, _ -> true })
        var current = true
        assertFalse(request.allow(from, "https://other.invalid", { current }) { _, _ -> current = false; true })
        assertEquals(listOf(target), request.decisions())
    }

    @Test
    fun noSecondUserAgentAfterCancellationOrRedirectDecision() = runBlocking {
        var fallbacks = 0
        suspend fun attempt(failure: Exception) = SubscriptionPayload.fetchWithHappFallback<String>(
            bodyOf = { it },
            preferred = { Result.failure(failure) },
            fallback = { fallbacks++; Result.success("unexpected") },
        )
        for (reason in RedirectFailure.Reason.entries) {
            val failure = RedirectFailure(reason)
            assertSame(failure, attempt(failure).exceptionOrNull())
        }
        val tooLarge = SubscriptionTooLarge()
        assertSame(tooLarge, attempt(tooLarge).exceptionOrNull())
        assertFailsWith<CancellationException> { attempt(CancellationException()) }
        assertEquals(0, fallbacks)
    }

    @Test
    fun legacyQueryTokensAndReturnedLinksStayOutOfLabels() {
        val sub = Json.decodeFromString(Subscription.serializer(),
            """{"url":"https://panel.invalid?test=one","title":"panel.invalid?test=one"}""")
        assertTrue(sub.approvedOrigins.isEmpty())
        assertEquals("panel.invalid", sub.displayName)
        assertEquals("panel.invalid", sub.copy(title = url).displayName)
        assertEquals("panel.invalid", sub.copy(name = "https%3A%2F%2Fother.invalid").displayName)
        assertEquals("Example", sub.copy(name = "Example").displayName)
        assertEquals("panel.invalid", AddInput.Kind.Subscription("$url#key").host)
        assertEquals("…", AddInput.Kind.Subscription("https://user:pass@panel.invalid").host)
    }
}
