package dev.local.veil.platform

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VpnPermissionRequestTest {
    @Test fun delayedPermissionAfterStopCannotGrantALaterRequest() = runBlocking {
        withTimeout(5_000) {
            val permission = VpnPermissionRequest()
            var launches = 0
            val old = async(start = CoroutineStart.UNDISPATCHED) { permission.ask { launches++ } }
            old.cancelAndJoin()
            assertFalse(permission.ask { launches++ })
            assertEquals(1, launches)
            permission.respond(true)
            val next = async(start = CoroutineStart.UNDISPATCHED) { permission.ask { launches++ } }
            assertFalse(next.isCompleted)
            permission.respond(false)
            assertFalse(next.await())
            assertEquals(2, launches)
        }
    }

    @Test fun failedLaunchAllowsRetryAndUnsolicitedResultsAreIgnored() = runBlocking {
        withTimeout(5_000) {
            val permission = VpnPermissionRequest()
            permission.respond(true)
            assertFailsWith<IllegalStateException> { permission.ask { error("Unavailable") } }
            assertFalse(permission.ask { permission.respond(false) })
            assertTrue(permission.ask { permission.respond(true) })
        }
    }
}
