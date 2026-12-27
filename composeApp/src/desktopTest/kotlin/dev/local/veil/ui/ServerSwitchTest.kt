package dev.local.veil.ui

import dev.local.veil.core.AppLanguage
import dev.local.veil.core.AppSettings
import dev.local.veil.core.GeoAssetSource
import dev.local.veil.core.GroupKind
import dev.local.veil.core.ProxyConfig
import dev.local.veil.core.ProxyProtocol
import dev.local.veil.core.ServerGroup
import dev.local.veil.core.SplitMode
import dev.local.veil.core.Subscription
import dev.local.veil.core.TunnelOptions
import dev.local.veil.platform.AppContainer
import dev.local.veil.platform.GeoService
import dev.local.veil.platform.ServerStore
import dev.local.veil.platform.SettingsStore
import dev.local.veil.platform.SubscriptionFetch
import dev.local.veil.platform.SubscriptionFetcher
import dev.local.veil.platform.VpnController
import dev.local.veil.platform.VpnPhase
import dev.local.veil.platform.VpnStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerSwitchTest {
    @Test fun commitOnlyAfterConfirmationAndIgnoreLateStoreEcho() = scenario {
        state.select("b", vpn.status.value)
        assertSaved("a")
        assertTrue(store.writes.isEmpty())
        assertEquals(listOf("b"), vpn.requests.map { it.first.id })
        state.select("c", vpn.status.value)
        vpn.respond(true)
        assertSaved("b")
        assertEquals("b", store.writes.single())
        assertFalse(state.switchingServer)
        store.selectionChanges.emit("a")
        yield()
        assertSaved("b")
        assertEquals(1, vpn.requests.size)
    }

    @Test fun pausedFailureNeverWritesCandidateOrRequestsRollback() = scenario(phase = VpnPhase.PAUSED) {
        state.select("b")
        assertSaved("a")
        vpn.respond(false)
        assertSaved("a")
        assertTrue(store.writes.isEmpty())
        assertEquals(listOf("b"), vpn.requests.map { it.first.id })
        assertEquals(BulletinKind.ERROR, state.bulletin?.kind)
        assertFalse(state.bulletin!!.text.contains("private-marker"))
    }

    @Test fun disconnectWinsAgainstAnAlreadyQueuedSuccess() = scenario {
        state.select("b")
        vpn.reply.complete(Result.success(Unit))
        state.toggleTunnel(VpnStatus(VpnPhase.CONNECTING))
        while (vpn.disconnects == 0 || !vpn.replied) yield()
        assertSaved("a")
        assertTrue(store.writes.isEmpty())
        assertEquals(1, vpn.requests.size)
        assertEquals(1, vpn.disconnects)
    }

    @Test fun cancelDuringPreparationStopsWithoutSendingAProfileOrAutoRestarting() = scenario {
        val gate = CompletableDeferred<Unit>()
        vpn.beforeSend = { gate.await() }
        state.saveSettings(state.settings.copy(autoConnect = true))
        state.select("b")
        assertTrue(state.switchingServer)
        state.toggleTunnel(vpn.status.value)
        gate.complete(Unit)
        while (vpn.disconnects == 0) yield()
        vpn.status.value = VpnStatus()
        state.autoConnectOnLaunch(vpn.status.value)
        yield()
        assertFalse(state.switchingServer)
        assertTrue(vpn.requests.isEmpty())
        assertSaved("a")
        assertTrue(store.writes.isEmpty())
    }

    @Test fun stoppedServiceInvalidatesLateConfirmation() = scenario {
        state.select("b")
        vpn.status.value = VpnStatus()
        vpn.respond(true)
        assertFalse(state.switchingServer)
        assertSaved("a")
        assertTrue(store.writes.isEmpty())
    }

    @Test fun externalChoiceWinsEvenBeforePreferenceCallbackArrives() = scenario {
        state.select("b")
        store.persisted = "c"
        vpn.respond(true)
        assertTrue(store.writes.isEmpty())
        store.selectionChanges.emit("c")
        while (state.selectedId != "c") yield()
        assertSaved("c")
    }

    @Test fun missingTargetNeverSwitchesAndPendingTargetCannotBeRemoved() = scenario {
        state.select("absent")
        assertTrue(vpn.requests.isEmpty())
        state.select("b")
        state.removeServer("b")
        assertTrue(state.servers.any { it.id == "b" })
        vpn.respond(true)
        assertSaved("b")
    }

    @Test fun targetGroupOptionsComeFromCandidateAndAreProtectedUntilReply() = scenario {
        state.select("balance")
        val (server, options) = vpn.requests.single()
        assertEquals("balance", server.id)
        assertEquals(listOf("b", "c"), options.balancerMembers.map { it.id })
        state.removeGroup("balance")
        state.removeServer("c")
        assertTrue(state.settings.groups.any { it.id == "balance" })
        assertTrue(state.servers.any { it.id == "c" })
        assertSaved("a")
        vpn.respond(true)
        assertSaved("balance")
    }

    @Test fun memberSelectionCommitsOnlyOnSuccessAndKeepsNewSettings() = scenario(selected = "group") {
        state.selectGroupMember("group", "c")
        assertTrue(vpn.requests.isEmpty())
        state.selectGroupMember("group", "b")
        val (target, options) = vpn.requests.single()
        assertEquals("group", target.id)
        assertEquals("b.invalid", target.address)
        assertEquals("b", options.groups.first { it.id == "group" }.selectedId)
        assertEquals("a", state.activeGroup?.selectedId)
        assertEquals("a", settings.load().groups.first { it.id == "group" }.selectedId)
        state.saveSettings(state.settings.copy(autoConnect = true))
        vpn.respond(true)
        assertEquals("b", state.activeGroup?.selectedId)
        assertEquals("b", settings.load().groups.first { it.id == "group" }.selectedId)
        assertTrue(settings.load().autoConnect)
        assertSaved("group")
        assertTrue(store.writes.isEmpty())
    }

    @Test fun failedMemberSwitchKeepsOldSettingsAndDoesNotTriggerRoutingReconnect() = scenario(selected = "group") {
        state.selectGroupMember("group", "b")
        state.applyRouting()
        vpn.respond(false)
        delay(500) // Allow the 400 ms routing debounce to fire if it was not cancelled.
        assertEquals("a", settings.load().groups.first { it.id == "group" }.selectedId)
        assertEquals("a.invalid", state.selected?.address)
        assertEquals(1, vpn.requests.size)
        assertSaved("group")
    }

    @Test fun splitEditWhileReloadingUsesConfirmedServerOnly() = scenario {
        state.select("b")
        vpn.status.value = VpnStatus(VpnPhase.CONNECTING)
        state.beginSplitEdit()
        state.setSplitMode(SplitMode.EXCLUDE)
        state.toggleSplitPackage("example.app")
        state.finishSplitEdit()
        assertSaved("a")
        assertEquals(1, vpn.requests.size)
        vpn.status.value = VpnStatus(VpnPhase.CONNECTED)
        vpn.respond(true)
        while (vpn.requests.size < 2) delay(10)
        assertEquals(listOf("b", "b"), vpn.requests.map { it.first.id })
        assertEquals(setOf("example.app"), settings.load().splitPackages)
        assertSaved("b")
    }

    @Test fun disconnectedSelectionIsStillImmediate() = scenario(phase = VpnPhase.DISCONNECTED) {
        state.select("b")
        assertSaved("b")
        assertTrue(vpn.requests.isEmpty())
    }

    private fun scenario(
        phase: VpnPhase = VpnPhase.CONNECTED,
        selected: String = "a",
        body: suspend Fixture.() -> Unit,
    ) = runBlocking {
        withTimeout(10_000) {
            withContext(Dispatchers.Main) {
                val lifetime = Job(coroutineContext[Job])
                val app = Fixture(phase, selected)
                try {
                    app.state = VeilState(app, CoroutineScope(coroutineContext + lifetime))
                    while (!app.state.subscriptionsLoaded || app.store.selectionChanges.subscriptionCount.value == 0) yield()
                    app.body()
                } finally {
                    app.vpn.reply.complete(Result.success(Unit))
                    lifetime.cancelAndJoin()
                }
            }
        }
    }

    private class Tunnel(phase: VpnPhase) : VpnController {
        override val status = MutableStateFlow(VpnStatus(phase))
        override val foreground = MutableStateFlow(false)
        override val coreAvailable = true
        override val coreVersion: String? = null
        val requests = mutableListOf<Pair<ProxyConfig, TunnelOptions>>()
        var disconnects = 0
        var beforeSend: suspend () -> Unit = {}
        val reply = CompletableDeferred<Result<Unit>>()
        var replied = false

        suspend fun respond(success: Boolean) {
            reply.complete(if (success) Result.success(Unit) else Result.failure(Exception("private-marker")))
            while (!replied) yield()
            yield()
        }

        override suspend fun reconnect(server: ProxyConfig, options: TunnelOptions): Result<Unit> {
            beforeSend()
            requests.add(server to options)
            // Model a service whose response can be delivered after cancellation.
            val result = withContext(NonCancellable) { reply.await() }
            replied = true
            return result
        }

        override suspend fun disconnect() { disconnects++ }
        override suspend fun connect(server: ProxyConfig, options: TunnelOptions): Nothing = error("Unexpected connect")
        override suspend fun probe(server: ProxyConfig, options: TunnelOptions): Nothing = error("Unexpected probe")
        override fun clearError(): Nothing = error("Unexpected reset")
    }

    private class MemoryStore(@Volatile var persisted: String?) : ServerStore {
        override val selectionChanges = MutableSharedFlow<String?>(extraBufferCapacity = 8)
        val writes = mutableListOf<String?>()
        override fun load() = listOf("a", "b", "c").map {
            ProxyConfig(id = it, name = "Same label", proto = ProxyProtocol.VLESS, address = "$it.invalid", port = 443)
        }
        override fun save(servers: List<ProxyConfig>): Nothing = error("Unexpected node changes")
        override fun loadSelectedId() = persisted
        override fun saveSelectedId(id: String?) {
            writes.add(id)
            persisted = id
        }
        override fun loadSubscriptions() = emptyList<Subscription>()
        override fun saveSubscriptions(subscriptions: List<Subscription>): Nothing = error("Unexpected source changes")
    }

    private class Fixture(phase: VpnPhase, selected: String) : AppContainer {
        lateinit var state: VeilState
        override val vpn = Tunnel(phase)
        override val store = MemoryStore(selected)
        fun assertSaved(id: String) {
            assertEquals(id, state.selectedId)
            assertEquals(id, store.loadSelectedId())
        }
        override val settings = object : SettingsStore {
            private var value = AppSettings(
                language = AppLanguage.EN, communityLists = emptyList(), autoConnect = false,
                groups = listOf(
                    ServerGroup(id = "group", memberIds = listOf("a", "b"), selectedId = "a"),
                    ServerGroup(id = "balance", kind = GroupKind.URLTEST, memberIds = listOf("b", "c")),
                ),
            )
            override fun load() = value
            override fun save(settings: AppSettings) { value = settings }
        }
        override val subscriptions = object : SubscriptionFetcher {
            override val deviceId = "test"
            override var userAgent = ""
            override fun regenerateDeviceId(): Nothing = error("Unexpected device change")
            override fun setDeviceId(raw: String): Nothing = error("Unexpected device change")
            override suspend fun fetch(
                url: String, userAgent: String?, hwid: String?, allowRedirect: suspend (String, String) -> Boolean,
            ): Result<SubscriptionFetch> = error("Unexpected request")
        }
        override val geo = object : GeoService {
            override val hasAssets = true
            override val directory: Nothing get() = error("Unexpected geo file access")
            override suspend fun download(source: GeoAssetSource, customGeoip: String, customGeosite: String): Nothing =
                error("Unexpected geo download")
        }
        override val geoDirectory: Nothing get() = error("Unexpected file access")
        override val logs: Nothing get() = error("Unexpected logs")
        override val update: Nothing get() = error("Unexpected update service")
        override val packages: Nothing get() = error("Unexpected packages")
        override val pinger: Nothing get() = error("Unexpected ping")
    }
}
