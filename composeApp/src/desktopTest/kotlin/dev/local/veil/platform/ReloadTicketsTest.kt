package dev.local.veil.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class ReloadTicketsTest {
    private fun scenario(block: suspend CoroutineScope.() -> Unit) {
        runBlocking { withTimeout(5_000) { block() } }
    }

    @Test fun onlyFirstClaimAndFirstMatchingCompletionCount() = scenario {
        val tickets = ReloadTickets<String>()
        assertEquals(null, tickets.claim("unknown"))
        var id = ""
        tickets.await("sample") {
            id = it
            assertTrue(id.isNotBlank())
            tickets.finish(id, Result.failure(IllegalStateException("before claim")))
            assertEquals("sample", tickets.claim(id))
            assertEquals(null, tickets.claim(id))
            tickets.finish(id, Result.success(Unit))
            tickets.finish(id, Result.failure(IllegalStateException("duplicate")))
        }
        assertEquals(null, tickets.claim(id))
    }

    @Test fun serviceAndDispatchFailuresReachTheCaller() = scenario {
        val tickets = ReloadTickets<String>()
        val failure = IllegalStateException("synthetic")
        val fromService = assertFailsWith<IllegalStateException> {
            tickets.await("sample") { id ->
                assertEquals("sample", tickets.claim(id))
                tickets.finish(id, Result.failure(failure))
            }
        }
        assertSame(failure, fromService)
        var late = ""
        val fromDispatch = assertFailsWith<IllegalStateException> {
            tickets.await("sample") { id ->
                late = id
                throw failure
            }
        }
        assertSame(failure, fromDispatch)
        assertEquals(null, tickets.claim(late))
    }

    @Test fun noServiceReplyExpiresTheUnclaimedRequest() = scenario {
        val tickets = ReloadTickets<String>(timeoutMillis = 20)
        var late = ""
        assertFailsWith<TimeoutException> { tickets.await("sample") { late = it } }
        assertEquals(null, tickets.claim(late))
        tickets.finish(late, Result.success(Unit))
    }

    @Test fun lateIntentIsRejectedEvenBeforeCallerCanResume() = scenario {
        val clock = TestTimeSource()
        val tickets = ReloadTickets<String>(clock = clock)
        assertFailsWith<TimeoutException> {
            tickets.await("sample") { id ->
                clock += 15.seconds
                assertEquals(null, tickets.claim(id))
            }
        }
    }

    @Test fun acceptedBeforeDeadlineWaitsForDefinitiveReply() = scenario {
        val clock = TestTimeSource()
        val tickets = ReloadTickets<String>(clock = clock)
        var id = ""
        val caller = async(start = CoroutineStart.UNDISPATCHED) {
            tickets.await("sample") {
                id = it
                clock += 14.seconds
                assertEquals("sample", tickets.claim(id))
                clock += 2.seconds
            }
        }
        assertFalse(caller.isCompleted)
        assertEquals(null, tickets.claim(id))
        tickets.finish(id, Result.success(Unit))
        caller.await()
    }

    @Test fun cancelledCallerCannotAuthorizeALateIntent() = scenario {
        val tickets = ReloadTickets<String>()
        var id = ""
        val caller = async(start = CoroutineStart.UNDISPATCHED) {
            tickets.await("sample") { id = it }
        }
        caller.cancel()
        assertEquals(null, tickets.claim(id))
        assertFailsWith<CancellationException> { caller.await() }
        assertEquals(null, tickets.claim(id))
    }

    @Test fun cancellationAfterAcceptanceDiscardsLateCompletion() = scenario {
        val tickets = ReloadTickets<String>()
        var id = ""
        val caller = async(start = CoroutineStart.UNDISPATCHED) {
            tickets.await("sample") { id = it }
        }
        assertEquals("sample", tickets.claim(id))
        caller.cancel()
        assertFailsWith<CancellationException> { caller.await() }
        tickets.finish(id, Result.success(Unit))
        assertEquals(null, tickets.claim(id))
    }

    @Test fun simultaneousRequestsHaveIndependentRepliesAndOneClaimant() = scenario {
        val tickets = ReloadTickets<String>()
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        val failure = IllegalArgumentException("second")
        val a = async(Dispatchers.Default) { tickets.await("sample") { first.complete(it) } }
        val b = async(Dispatchers.Default) {
            assertFailsWith<IllegalArgumentException> { tickets.await("independent") { second.complete(it) } }
        }
        val firstId = first.await()
        val secondId = second.await()
        assertNotEquals(firstId, secondId)
        val claims = List(16) { async(Dispatchers.Default) { tickets.claim(firstId) } }
        assertEquals(1, claims.awaitAll().count { it == "sample" })
        assertEquals("independent", tickets.claim(secondId))
        tickets.finish(secondId, Result.failure(failure))
        assertSame(failure, b.await())
        assertFalse(a.isCompleted)
        tickets.finish(firstId, Result.success(Unit))
        a.await()
    }
}
