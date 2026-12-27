package dev.local.veil.platform

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TunnelTransactionsTest {
    private val ops = TunnelTransactions()
    private val token = ops.advance()
    private val events = mutableListOf<String>()

    private fun switch(hot: Boolean, vararg successful: String) = ops.run(token) {
        ops.replace(token, "A", "B", hotReload = {
            events += "hot $it"
            hot
        }, restart = {
            events += "start $it"
            it in successful
        })
    }

    @Test fun hotChangeDoesNotRestart() {
        assertEquals(SwitchResult.APPLIED, switch(true))
        assertEquals(listOf("hot B"), events)
    }

    @Test fun coldFallbackStopsAfterSuccess() {
        assertEquals(SwitchResult.APPLIED, switch(false, "B"))
        assertEquals(listOf("hot B", "start B"), events)
    }

    @Test fun oneAttemptToRestoreOldProfileIsNotASuccessfulChange() {
        assertEquals(SwitchResult.RESTORED, switch(false, "A"))
        assertEquals(listOf("hot B", "start B", "start A"), events)
    }

    @Test fun twoFailuresStopWithoutAdditionalRetries() {
        assertEquals(SwitchResult.FAILED, switch(false))
        assertEquals(listOf("hot B", "start B", "start A"), events)
    }

    @Test fun delayedRecoveryCannotReplaceNewProfile() {
        val delayed = { ops.run(token) { events.add("recover A") } }
        val fresh = ops.advance()
        assertTrue(ops.run(fresh) { events.add("start B") } == true)
        assertNull(delayed())
        assertNull(switch(true))
        assertEquals(listOf("start B"), events)
    }

    @Test fun revokeDuringRestartPreventsRollbackAndPublication() {
        assertNull(ops.run(token) {
            ops.replace(token, "A", "B", hotReload = { false }, restart = {
                events += it
                ops.advance()
                false
            })
        })
        assertEquals(listOf("B"), events)
    }

    @Test fun cancellationDuringHotChangePreventsColdFallback() {
        assertNull(ops.run(token) {
            ops.replace(token, "A", "B", hotReload = {
                ops.advance()
                false
            }, restart = { error("superseded restart") })
        })
    }

    @Test fun blockingNativeCallAndStopNeverOverlap() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val stopRequested = CountDownLatch(1)
        var published: Boolean? = null
        val background = thread(isDaemon = true) {
            published = ops.run(token) {
                events += "start"
                entered.countDown()
                check(released.await(5, TimeUnit.SECONDS))
                events += "return"
                true
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stop = thread(isDaemon = true) {
                val fresh = ops.advance()
                stopRequested.countDown()
                ops.run(fresh) { events.add("close") }
            }
            assertTrue(stopRequested.await(5, TimeUnit.SECONDS))
            assertFalse(ops.current(token))
            released.countDown()
            stop.join(5000)
            background.join(5000)
            assertFalse(stop.isAlive || background.isAlive)
            assertNull(published)
            assertEquals(listOf("start", "return", "close"), events)
        } finally {
            released.countDown()
        }
    }
}
