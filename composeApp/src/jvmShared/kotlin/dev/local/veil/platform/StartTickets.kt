package dev.local.veil.platform

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One unclaimed start per app process. The service receives only a random ID.
 * Keep the timeout independent of activity lifecycle and check elapsed time at
 * delivery as well, since the scheduler may have been asleep with the device.
 * The receipt acknowledges collection, not successful routing or connectivity.
 */
internal class StartTickets<T : Any>(
    private val nowMillis: () -> Long,
    private val timeoutMillis: Long = 15_000,
) {
    private class Entry<T>(
        val id: String,
        val value: T,
        val created: Long,
        val expiry: Job,
        val receipt: CompletableDeferred<Boolean>,
    )

    private val scope = CoroutineScope(Dispatchers.Default)
    private var pending: Entry<T>? = null

    init { require(timeoutMillis > 0) }

    fun submit(value: T, send: (String) -> Unit): Deferred<Boolean> {
        val id = UUID.randomUUID().toString()
        val receipt = CompletableDeferred<Boolean>()
        // Do not capture the profile in a delayed task or a completion callback.
        val expiry = scope.launch(start = CoroutineStart.LAZY) {
            delay(timeoutMillis)
            cancel(id)
        }
        receipt.invokeOnCompletion { error -> if (error != null) cancel(id) }
        val previous = synchronized(this) {
            val old = pending
            pending = Entry(id, value, nowMillis(), expiry, receipt)
            old
        }
        previous?.reject()
        expiry.start()
        try {
            send(id)
        } catch (failure: Throwable) {
            cancel(id)
            throw failure
        }
        return receipt
    }

    private fun take(id: String?): Entry<T>? = synchronized(this) {
        val entry = pending ?: return null
        if (id != null && id != entry.id) return null
        pending = null
        entry
    }

    fun claim(id: String, accept: (T) -> Boolean = { true }): T? {
        val entry = take(id) ?: return null
        entry.expiry.cancel()
        val valid = nowMillis() - entry.created in 0 until timeoutMillis && accept(entry.value)
        return if (entry.receipt.complete(valid) && valid) entry.value else null
    }

    fun cancel() = cancel(null)
    private fun cancel(id: String?) { take(id)?.reject() }
    private fun Entry<T>.reject() {
        expiry.cancel()
        receipt.complete(false)
    }
}
