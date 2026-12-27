package dev.local.veil.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeoutException
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** In-process acknowledgements. Only the opaque ID travels with the reload intent. */
internal class ReloadTickets<T : Any>(
    private val timeoutMillis: Long = 15_000,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private class Ticket<T>(val owner: Job, val sent: TimeMark, val payload: T) {
        var claimed = false
        val reply = CompletableDeferred<Result<Unit>>()
    }

    private val pending = mutableMapOf<String, Ticket<T>>()

    suspend fun await(payload: T, dispatch: (String) -> Unit) {
        val owner = currentCoroutineContext().job
        owner.ensureActive()
        val id = UUID.randomUUID().toString()
        val ticket = Ticket(owner, clock.markNow(), payload)
        synchronized(pending) { pending[id] = ticket }
        try {
            dispatch(id)
            val remaining = timeoutMillis - ticket.sent.elapsedNow().inWholeMilliseconds
            val result = withTimeoutOrNull(remaining) { ticket.reply.await() } ?: run {
                owner.ensureActive()
                // Once claimed the service may already have changed the tunnel. Wait for
                // its definitive result, even if the caller's dispatcher was blocked.
                synchronized(pending) {
                    if (!ticket.claimed) {
                        pending.remove(id)
                        throw TimeoutException("VPN service did not accept the reload request")
                    }
                }
                ticket.reply.await()
            }
            owner.ensureActive()
            result.getOrThrow()
        } finally {
            synchronized(pending) { pending.remove(id) }
        }
    }

    fun claim(id: String): T? = synchronized(pending) {
        val ticket = pending[id] ?: return null
        // Check the deadline here too: Android can deliver the intent before the
        // suspended caller gets a chance to process its timeout or cancellation.
        if (ticket.claimed || !ticket.owner.isActive ||
            ticket.sent.elapsedNow().inWholeMilliseconds >= timeoutMillis
        ) return null
        ticket.claimed = true
        ticket.payload
    }

    fun finish(id: String, result: Result<Unit>) {
        val ticket = synchronized(pending) {
            val entry = pending[id] ?: return
            if (!entry.claimed) return
            pending.remove(id)
            entry
        }
        ticket.reply.complete(result)
    }
}
