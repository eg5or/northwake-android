package dev.local.veil.ui

import dev.local.veil.core.Subscription
import dev.local.veil.core.sourceLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RedirectPromptTest {
    private val origin = "https://panel.invalid"
    private val destination = "https://mirror.invalid:8443"
    private val sourceA = "$origin/one?test=1"
    private val sourceB = "$origin/one?test=2"

    private fun CoroutineScope.enqueue(prompts: RedirectPrompts, source: String) =
        async(start = CoroutineStart.UNDISPATCHED) { prompts.ask(origin, destination, source) }

    @Test fun identicalHostsRequireSeparateAnswersAndIgnoreStaleButtons() = runBlocking {
        val prompts = RedirectPrompts()
        val a = enqueue(prompts, sourceA)
        val first = assertNotNull(prompts.current)
        val b = enqueue(prompts, sourceB)
        assertSame(first, prompts.current)
        assertEquals(origin, first.origin)
        assertEquals(destination, first.destination)
        prompts.answer(first, allow = false)
        val second = assertNotNull(prompts.current)
        assertNotSame(first, second)
        prompts.answer(first, allow = true)
        assertSame(second, prompts.current)
        prompts.answer(second, allow = true)
        assertFalse(a.await())
        assertTrue(b.await())
        assertNull(prompts.current)
    }

    @Test fun cancellingVisibleAndWaitingCoroutinesAdvancesQueue() = runBlocking {
        val prompts = RedirectPrompts()
        val a = enqueue(prompts, sourceA)
        val first = assertNotNull(prompts.current)
        val b = enqueue(prompts, sourceB)
        val c = enqueue(prompts, sourceA)
        b.cancelAndJoin()
        assertSame(first, prompts.current)
        a.cancelAndJoin()
        val last = assertNotNull(prompts.current)
        assertNotSame(first, last)
        prompts.answer(first, allow = true)
        assertSame(last, prompts.current)
        prompts.answer(last, allow = false)
        assertNull(prompts.current)
        assertFalse(c.await())
    }

    @Test fun revokingOneSourceRejectsAllItsRequestsAndKeepsOtherSources() = runBlocking {
        val prompts = RedirectPrompts()
        val a = enqueue(prompts, sourceA)
        val first = assertNotNull(prompts.current)
        val b = enqueue(prompts, sourceB)
        val c = enqueue(prompts, sourceA)
        prompts.cancel(sourceA)
        val remaining = assertNotNull(prompts.current)
        assertNotSame(first, remaining)
        prompts.answer(remaining, allow = true)
        assertNull(prompts.current)
        assertFalse(a.await())
        assertTrue(b.await())
        assertFalse(c.await())
    }

    @Test fun neverOffersPrivateLinksOrInsecureDestinations() = runBlocking {
        val prompts = RedirectPrompts()
        withTimeout(2_000) {
            assertFalse(prompts.ask(sourceA, destination, sourceA))
            assertFalse(prompts.ask(origin, origin, sourceA))
            for (value in listOf("http://mirror.invalid", "$destination/path", "$destination?test", "$destination#test")) {
                assertFalse(isApprovedOrigin(value))
                assertFalse(prompts.ask(origin, value, sourceA))
            }
        }
        assertNull(prompts.current)
    }

    @Test fun labelsNeverEchoSubscriptionLinksOrPaths() {
        val sub = Subscription(url = sourceA, title = sourceA)
        assertEquals("panel.invalid", sub.sourceTitle())
        assertEquals("panel.invalid", sub.copy(name = "/one?test=1").sourceTitle())
        assertEquals("panel.invalid", sub.copy(title = "panel.invalid?test=1").sourceTitle())
        assertEquals("panel.invalid", sub.copy(title = "https%3A%2F%2Fpanel.invalid%2Fone").sourceTitle())
        assertEquals("Home", sub.copy(name = "Home").sourceTitle())
        assertEquals("Region #2", sourceLabel("Region #2", "Server"))
    }
}
