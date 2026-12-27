package dev.local.veil.ui

import dev.local.veil.core.AppLanguage
import dev.local.veil.core.AppSettings
import dev.local.veil.core.GeoAssetSource
import dev.local.veil.core.ProxyConfig
import dev.local.veil.core.RedirectFailure
import dev.local.veil.core.Subscription
import dev.local.veil.core.TunnelOptions
import dev.local.veil.platform.AppContainer
import dev.local.veil.platform.GeoService
import dev.local.veil.platform.ServerStore
import dev.local.veil.platform.SettingsStore
import dev.local.veil.platform.SubscriptionFetch
import dev.local.veil.platform.SubscriptionFetcher
import dev.local.veil.platform.VpnController
import dev.local.veil.platform.VpnStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionFlowTest {
    private companion object {
        const val ORIGIN = "https://panel.invalid"
        const val SOURCE = "$ORIGIN/list?token=synthetic"
        const val INITIAL = "https://first.invalid"
        const val NEXT = "https://second.invalid:8443"
        const val ONE = "vless://11111111-2222-3333-4444-555555555555@a.invalid:443?security=tls#A"
        const val TWO = "vless://22222222-2222-3333-4444-555555555555@b.invalid:443?security=tls#B"
    }

    @Test fun declinedImportSavesNothingAndRetryImportsEntireList() = flow {
        val declined = submit()
        answer(false)
        val message = assertNotNull(declined.await())
        assertFalse("synthetic" in message)
        assertFalse(state.busy)
        assertTrue(state.servers.isEmpty())
        assertTrue(state.subscriptions.isEmpty())
        assertTrue(app.store.loadSubscriptions().isEmpty())
        assertTrue(panel.visited.isEmpty())

        importList()
        assertEquals(listOf(INITIAL), panel.visited)
        assertEquals(2, subscription.nodeCount)
        assertTrue(state.servers.all { it.source == SOURCE })
        assertEquals(setOf("a.invalid", "b.invalid"), state.servers.map { it.address }.toSet())
    }

    @Test fun automaticRefreshUsesSavedGrantButPausesForANewDestination() = flow {
        importList()
        state.refreshSubscription(subscription, automatic = true)
        finishWithoutPrompt()
        assertEquals(listOf(INITIAL, INITIAL), panel.visited)

        val before = state.servers
        val old = subscription
        panel.destination = NEXT
        panel.body = TWO
        state.refreshSubscription(subscription, automatic = true)
        finishWithoutPrompt()
        assertTrue(state.needsRedirectReview(SOURCE))
        assertEquals(before, state.servers)
        assertEquals(old, subscription)
        assertEquals(listOf(old), app.store.loadSubscriptions())
        assertFalse(NEXT in panel.visited)

        state.refreshSubscription(subscription)
        answer(true)
        finishWithoutPrompt()
        assertFalse(state.needsRedirectReview(SOURCE))
        assertEquals(listOf(INITIAL, NEXT), subscription.approvedOrigins)
        assertEquals(listOf(subscription), app.store.loadSubscriptions())
        assertEquals("b.invalid", state.servers.single().address)
        assertEquals(NEXT, panel.visited.last())
    }

    @Test fun invalidResponseDoesNotCommitNewGrantOrReplaceNodes() = flow {
        importList()
        val before = state.servers
        panel.destination = NEXT
        panel.body = "not a subscription"
        state.refreshSubscription(subscription)
        answer(true)
        finishWithoutPrompt()
        assertEquals(NEXT, panel.visited.last())
        assertEquals(before, state.servers)
        assertEquals(listOf(INITIAL), subscription.approvedOrigins)
        assertEquals(listOf(subscription), app.store.loadSubscriptions())
    }

    @Test fun revocationDiscardsLateResponseEvenWhenDownloadIsNotARefreshJob() = flow {
        importList()
        val before = state.servers
        panel.destination = NEXT
        panel.body = TWO
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        panel.afterGrant = {
            arrived.complete(Unit)
            release.await()
        }
        val pending = submit()
        answer(true)
        arrived.await()
        state.revokeRedirects(SOURCE)
        release.complete(Unit)
        assertNotNull(pending.await())
        assertTrue(subscription.approvedOrigins.isEmpty())
        assertEquals(listOf(subscription), app.store.loadSubscriptions())
        assertEquals(before, state.servers)
        assertFalse(state.busy)
    }

    @Test fun removalDismissesPendingDecisionAndStaleApprovalCannotRestoreSource() = flow {
        importList()
        panel.destination = NEXT
        state.refreshSubscription(subscription)
        val stale = question()
        state.removeSubscription(subscription)
        assertNull(state.redirects.current)
        state.redirects.answer(stale, allow = true)
        finishWithoutPrompt()
        assertFalse(NEXT in panel.visited)
        assertTrue(state.servers.isEmpty())
        assertTrue(state.subscriptions.isEmpty())
        assertTrue(app.store.loadSubscriptions().isEmpty())
        assertFalse(state.needsRedirectReview(SOURCE))
    }

    // Swing supplies only the main dispatcher. No windows or platform clients are created.
    private fun flow(test: suspend Scenario.() -> Unit) = runBlocking {
        withTimeout(10_000) {
            val app = MemoryApp()
            withContext(Dispatchers.Main) { Scenario(this, app).test() }
            // All child jobs have finished, including any queued VPN actions.
            assertEquals(0, app.vpn.actions)
        }
    }

    private class Scenario(private val scope: CoroutineScope, val app: MemoryApp) {
        val state = VeilState(app, scope)
        val panel = app.subscriptions
        val subscription get() = state.subscriptions.single()

        fun submit() = scope.async { state.submitAdd(SOURCE) }

        suspend fun question(): RedirectPrompts.Question {
            while (state.redirects.current == null) yield()
            return assertNotNull(state.redirects.current)
        }

        suspend fun answer(allow: Boolean) {
            val question = question()
            assertEquals(ORIGIN, question.origin)
            assertEquals(panel.destination, question.destination)
            state.redirects.answer(question, allow)
        }

        suspend fun importList() {
            val result = submit()
            answer(true)
            assertNull(result.await())
            assertEquals(listOf(INITIAL), subscription.approvedOrigins)
            assertEquals(listOf(subscription), app.store.loadSubscriptions())
            assertNull(state.redirects.current)
        }

        suspend fun finishWithoutPrompt() {
            while (state.busy) {
                assertNull(state.redirects.current)
                yield()
            }
            assertNull(state.redirects.current)
        }
    }

    private class Panel : SubscriptionFetcher {
        var destination = INITIAL
        var body = "$ONE\n$TWO"
        val visited = mutableListOf<String>()
        var afterGrant: suspend () -> Unit = {}
        override val deviceId = "test-device"
        override var userAgent = ""
        override fun regenerateDeviceId(): Nothing = error("Unexpected device change")
        override fun setDeviceId(raw: String): Nothing = error("Unexpected device change")

        override suspend fun fetch(
            url: String,
            userAgent: String?,
            hwid: String?,
            allowRedirect: suspend (String, String) -> Boolean,
        ): Result<SubscriptionFetch> {
            assertEquals(SOURCE, url)
            if (!allowRedirect(ORIGIN, destination)) {
                return Result.failure(RedirectFailure(RedirectFailure.Reason.DENIED))
            }
            visited.add(destination)
            afterGrant()
            return Result.success(SubscriptionFetch(body))
        }
    }

    private class MemoryStore : ServerStore {
        @Volatile private var nodes = emptyList<ProxyConfig>()
        private var entries = emptyList<Subscription>()
        private var selected: String? = null
        override fun load() = nodes
        override fun save(servers: List<ProxyConfig>) { nodes = servers }
        override fun loadSelectedId() = selected
        override fun saveSelectedId(id: String?) { selected = id }
        override fun loadSubscriptions() = entries
        override fun saveSubscriptions(subscriptions: List<Subscription>) { entries = subscriptions }
    }

    private class NoTunnel : VpnController {
        var actions = 0
        override val status = MutableStateFlow(VpnStatus())
        override val foreground = MutableStateFlow(false)
        override val coreAvailable = false
        override val coreVersion: String? = null
        private fun unexpected(): Nothing {
            actions++
            error("Unexpected VPN action")
        }
        override suspend fun connect(server: ProxyConfig, options: TunnelOptions): Result<Unit> = unexpected()
        override suspend fun reconnect(server: ProxyConfig, options: TunnelOptions): Result<Unit> = unexpected()
        override suspend fun probe(server: ProxyConfig, options: TunnelOptions): Boolean = unexpected()
        override suspend fun disconnect(): Unit = unexpected()
        override suspend fun resume(): Unit = unexpected()
        override fun clearError(): Unit = unexpected()
    }

    private class MemoryApp : AppContainer {
        override val subscriptions = Panel()
        override val vpn = NoTunnel()
        override val store = MemoryStore()
        override val settings = object : SettingsStore {
            private var value = AppSettings(language = AppLanguage.EN, autoRefreshHours = 6, communityLists = emptyList())
            override fun load() = value
            override fun save(settings: AppSettings) { value = settings }
        }
        override val geo = object : GeoService {
            override val hasAssets = true
            override val directory: String get() = error("Unexpected geo file access")
            override suspend fun download(source: GeoAssetSource, customGeoip: String, customGeosite: String): Result<Unit> =
                error("Unexpected geo download")
        }
        override val geoDirectory: Nothing get() = error("Unexpected file access")
        override val logs: Nothing get() = error("Unexpected logs")
        override val update: Nothing get() = error("Unexpected update service")
        override val packages: Nothing get() = error("Unexpected packages")
        override val pinger: Nothing get() = error("Unexpected ping")
    }
}
