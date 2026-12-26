package dev.local.veil.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinkRefreshTest {
    @Test
    fun identicalLinkIsRefreshedOnceAfterLoss() {
        val link = LinkRefresh("wifi", "same")
        link.available("wifi")
        assertFalse(link.changed("wifi", "same"))
        link.lost("wifi")
        assertFalse(link.changed("wifi", "same"))
        link.available("wifi")
        assertTrue(link.changed("wifi", "same"))
        assertFalse(link.changed("wifi", "same"))
    }

    @Test
    fun staleCallbacksCannotResetTheNewLink() {
        val link = LinkRefresh("wifi", "same")
        link.available("mobile")
        assertTrue(link.changed("mobile", "same"))
        link.lost("wifi")
        assertFalse(link.validation("wifi", false))
        assertFalse(link.changed("wifi", "old"))
        assertFalse(link.changed("mobile", "same"))
        assertTrue(link.changed("mobile", "new-gateway"))
    }

    @Test
    fun captivePortalRecoveryRequiresARealTransition() {
        val link = LinkRefresh("wifi", "stable")
        assertFalse(link.validation("wifi", true))
        assertFalse(link.validation("wifi", false))
        assertFalse(link.validation("wifi", false))
        assertTrue(link.validation("wifi", true))
        assertFalse(link.validation("wifi", true))
    }

    @Test
    fun offlineStartWaitsForLinkProperties() {
        val link = LinkRefresh<String, String>(null, null)
        link.available("wifi")
        assertFalse(link.validation("wifi", false))
        assertFalse(link.validation("wifi", true))
        assertTrue(link.changed("wifi", "first"))
        assertFalse(link.changed("wifi", "first"))
    }
}
