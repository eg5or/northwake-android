package dev.local.veil.platform

import java.util.concurrent.atomic.AtomicLong

/**
 * A coroutine can be cancelled while the JNI call it dispatched is still running.
 * Invalidate first, then serialize the entire stop / open / start operation, including
 * rollback. Never wait for a coroutine on the service thread.
 */
internal class TunnelTransactions {
    private val sequence = AtomicLong()
    private val monitor = Any()
    val revision: Long get() = sequence.get()
    fun advance(): Long = sequence.incrementAndGet()
    fun current(token: Long): Boolean = revision == token

    fun <T : Any> run(token: Long, operation: () -> T): T? = synchronized(monitor) {
        if (!current(token)) return null
        operation().takeIf { current(token) }
    }

    /** Caller holds the transaction lock. A failed replacement can leave a partial
     * native handle, so restart must dispose of the last attempt before starting.
     */
    fun <T> replace(
        token: Long,
        previous: T,
        candidate: T,
        hotReload: (T) -> Boolean,
        restart: (T) -> Boolean,
    ): SwitchResult {
        if (!current(token)) return SwitchResult.SUPERSEDED
        if (hotReload(candidate)) return result(token, SwitchResult.APPLIED)
        if (!current(token)) return SwitchResult.SUPERSEDED
        if (restart(candidate)) return result(token, SwitchResult.APPLIED)
        if (!current(token)) return SwitchResult.SUPERSEDED
        return result(token, if (restart(previous)) SwitchResult.RESTORED else SwitchResult.FAILED)
    }

    private fun result(token: Long, outcome: SwitchResult): SwitchResult =
        if (current(token)) outcome else SwitchResult.SUPERSEDED
}

internal enum class SwitchResult { APPLIED, RESTORED, FAILED, SUPERSEDED }
