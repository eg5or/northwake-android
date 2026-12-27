package dev.local.veil.platform

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartTicketsTest {
    private fun scenario(block: suspend CoroutineScope.() -> Unit) {
        runBlocking { withTimeout(5_000) { block() } }
    }

    @Test fun onlyOneConcurrentReceiverGetsThePayload() = scenario {
        val starts = StartTickets<String>({ 0 })
        var id = ""
        val delivered = starts.submit("fixture") { id = it }
        assertEquals(id, UUID.fromString(id).toString())
        assertNull(starts.claim("not-issued"))
        assertFalse(delivered.isCompleted)
        val claims = List(24) { async(Dispatchers.Default) { starts.claim(id) } }
        assertEquals(listOf("fixture"), claims.awaitAll().filterNotNull())
        assertTrue(delivered.await())
        assertNull(starts.claim(id))
    }

    @Test fun elapsedTimeIncludesSleepEvenBeforeTimerDelivery() = scenario {
        var clock = 123L
        val starts = StartTickets<String>({ clock })
        var id = ""
        val receipt = starts.submit("expired") { id = it }
        clock += 15_000
        assertNull(starts.claim(id))
        assertFalse(receipt.await())
        val next = starts.submit("valid") { id = it }
        clock += 14_999
        assertEquals("valid", starts.claim(id))
        assertTrue(next.await())
    }

    @Test fun senderGetsFailureEvenWhenAndroidNeverDelivers() = scenario {
        val starts = StartTickets<String>({ 0 }, timeoutMillis = 15)
        var id = ""
        val receipt = starts.submit("undelivered") { id = it }
        assertFalse(receipt.await())
        assertNull(starts.claim(id))
    }

    @Test fun failedSendCannotRevokeANewerDispatch() = scenario {
        val starts = StartTickets<String>({ 0 })
        var first = ""
        var next = ""
        assertFailsWith<IllegalStateException> {
            starts.submit("first") { id ->
                first = id
                starts.submit("second") { next = it }
                error("unavailable")
            }
        }
        assertNotEquals(first, next)
        assertNull(starts.claim(first))
        assertEquals("second", starts.claim(next))
    }

    @Test fun cancellationAndStopWithdrawUnclaimedRequests() = scenario {
        val starts = StartTickets<String>({ 0 })
        var id = ""
        val cancelled = starts.submit("withdrawn") { id = it }
        cancelled.cancel()
        assertNull(starts.claim(id))
        val stopped = starts.submit("stopped") { id = it }
        starts.cancel()
        assertFalse(stopped.await())
        assertNull(starts.claim(id))
    }

    @Test fun replacementAndRevisionMismatchBothResolveTheSender() = scenario {
        val starts = StartTickets<String>({ 0 })
        var first = ""
        val old = starts.submit("old") { first = it }
        var latest = ""
        val newer = starts.submit("new") { latest = it }
        assertFalse(old.await())
        assertNull(starts.claim(first))
        assertNull(starts.claim(latest) { false })
        assertFalse(newer.await())
        assertNull(starts.claim(latest))
    }

    @Test fun processReplacementHasNoFallbackProfile() = scenario {
        val first = StartTickets<String>({ 0 })
        val second = StartTickets<String>({ 0 })
        var old = ""
        first.submit("previous") { old = it }
        var current = ""
        second.submit("current") { current = it }
        assertNull(second.claim(old))
        assertEquals("current", second.claim(current))
        first.cancel()
    }
}
