package dev.local.veil.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.local.veil.core.AddInput
import dev.local.veil.core.AppSettings
import dev.local.veil.core.DnsSettings
import dev.local.veil.core.GroupKind
import dev.local.veil.core.NodeAnnotation
import dev.local.veil.core.Pairing
import dev.local.veil.core.PingMode
import dev.local.veil.core.ProxyConfig
import dev.local.veil.core.ProxyPingRequest
import dev.local.veil.core.RedirectFailure
import dev.local.veil.core.RoutingPreset
import dev.local.veil.core.RoutingRule
import dev.local.veil.core.ServerGroup
import dev.local.veil.core.ShareLink
import dev.local.veil.core.SplitMode
import dev.local.veil.core.Subscription
import dev.local.veil.core.SubscriptionPayload
import dev.local.veil.core.SubscriptionRedirect
import dev.local.veil.core.SubscriptionTooLarge
import dev.local.veil.core.TransferPayload
import dev.local.veil.core.TunnelOptions
import dev.local.veil.core.newId
import dev.local.veil.core.resolveSavedServer
import dev.local.veil.core.selectionAfterImport
import dev.local.veil.platform.AppContainer
import dev.local.veil.platform.AppEntry
import dev.local.veil.platform.ReceiveSession
import dev.local.veil.platform.SubscriptionFetch
import dev.local.veil.platform.SubscriptionUsage
import dev.local.veil.platform.VpnPhase
import dev.local.veil.platform.VpnStatus
import dev.local.veil.platform.subscriptionHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class VeilState(
    private val container: AppContainer,
    private val scope: CoroutineScope,
) {
    val openNotificationSettings: (() -> Unit)? get() = container.openNotificationSettings

    var settings by mutableStateOf(container.settings.load().migrated())
        private set
    var servers by mutableStateOf<List<ProxyConfig>>(emptyList())
        private set
    var subscriptions by mutableStateOf<List<Subscription>>(emptyList())
        private set
    var subscriptionsLoaded by mutableStateOf(false)
        private set
    var selectedId by mutableStateOf<String?>(null)
        private set

    private val notify: (String, BulletinKind) -> Unit = { text, kind -> showBulletin(text, kind) }
    internal val community = CommunityState(container, scope, notify, { settings }, ::saveSettings, ::applyRouting)
    internal val ping = PingState(container, scope, notify, { settings }, ::saveSettings, { servers }, { tunnelOptions() })
    internal val updates = UpdateState(container, scope, notify)
    internal val tools = CoreToolsState(container, scope, notify, { settings }, ::saveSettings, { tunnelOptions() })

    private fun syncCoreLanguage(language: dev.local.veil.core.AppLanguage) {
        val effective = if (language == dev.local.veil.core.AppLanguage.SYSTEM) systemLanguage() else language
        container.vpn.setCoreEnglish(effective != dev.local.veil.core.AppLanguage.RU)
    }

    private fun syncUserAgent(s: AppSettings) {
        container.subscriptions.userAgent = when (s.spoofPreset) {
            dev.local.veil.core.SpoofPreset.HAPP -> ""
            dev.local.veil.core.SpoofPreset.VEIL -> dev.local.veil.AppVersion.USER_AGENT
            dev.local.veil.core.SpoofPreset.CUSTOM -> s.userAgent.trim()
        }
    }

    private val sourcesReady = CompletableDeferred<Boolean>()
    internal val redirects = RedirectPrompts()
    private val redirectReview = mutableStateMapOf<String, Boolean>()
    private val sourceRequests = mutableMapOf<String, SubscriptionRedirect>()

    init {
        syncCoreLanguage(settings.language)
        syncUserAgent(settings)
        scope.launch(Dispatchers.IO) {
            try {
                val loadedSettings = container.settings.load()
                val savedServers = container.store.load()
                val savedSources = container.store.loadSubscriptions()
                val savedSelection = container.store.loadSelectedId()
                community.load(loadedSettings.communityLists)
                withContext(Dispatchers.Main) {
                    servers = savedServers
                    subscriptions = savedSources
                    selectedId = resolveSavedServer(savedSelection, savedServers, settings.groups)?.id
                    if (savedSelection != null && selectedId == null) reportMissingSelection()
                    subscriptionsLoaded = true
                    sourcesReady.complete(true)
                }
            } catch (cancel: CancellationException) {
                sourcesReady.cancel()
                throw cancel
            } catch (_: Exception) {
                sourcesReady.complete(false)
                withContext(Dispatchers.Main) {
                    showBulletin(storageError(), BulletinKind.ERROR)
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                container.store.selectionChanges.collect { id ->
                    // SharedPreferences callbacks can be buffered behind a newer selection.
                    if (id != selectedId && id == container.store.loadSelectedId()) {
                        val resolved = resolveSavedServer(id, servers, settings.groups)?.id
                        if (resolved != selectedId) {
                            // A widget may have committed a different profile.
                            connectJob?.cancel()
                            if (pendingSwitch != null) cancelSwitch()
                            selectedId = resolved
                        }
                    }
                }
            }
        }
    }
    private fun storageError(): String =
        tr("Не удалось прочитать сохранённые подписки. Перезапустите приложение.",
           "Could not read stored subscriptions. Restart the app.")

    private var operationBusy by mutableStateOf(false)
    private val subscriptionRefreshJobs = mutableStateMapOf<String, Job>()
    val busy: Boolean get() = operationBusy || subscriptionRefreshJobs.isNotEmpty()
    private var connectJob: Job? = null
    private var switchJob: Job? = null
    private var pendingSwitch by mutableStateOf<PendingSwitch?>(null)
    internal val switchingServer: Boolean get() = pendingSwitch != null
    private var applyingRoutes = false
    private var manualTunnelAction = false

    var checking by mutableStateOf(false)
        private set

    var checkingServer by mutableStateOf<ProxyConfig?>(null)
        private set

    var bulletin by mutableStateOf<Bulletin?>(null)
        private set
    var apps by mutableStateOf<List<AppEntry>>(emptyList())
        private set

    var geoAvailable by mutableStateOf(container.geo.hasAssets)
        private set
    var geoBusy by mutableStateOf(false)
        private set
    var geoProgress by mutableStateOf<dev.local.veil.platform.GeoDownloadProgress?>(null)
        private set
    var geoError by mutableStateOf<String?>(null)
        private set
    var routingError by mutableStateOf<String?>(null)
        private set
    private var routingApplyJob: Job? = null
    private var routingApplyPending = false

    fun applyRouting() {
        routingApplyPending = true
        if (routingApplyJob?.isActive == true) return
        routingApplyJob = scope.launch {
            while (routingApplyPending) {
                routingApplyPending = false
                kotlinx.coroutines.delay(400)
                switchJob?.join()
                connectJob?.join()

                kotlinx.coroutines.withTimeoutOrNull(30_000) {
                    while (container.vpn.status.value.isBusy) kotlinx.coroutines.delay(100)
                }
                if (switchJob?.isActive == true) {
                    routingApplyPending = true
                    continue
                }
                if (!container.vpn.status.value.isConnected) return@launch
                val server = selected ?: return@launch
                routingError = null
                applyingRoutes = true
                try {
                    container.vpn.reconnect(server, tunnelOptions()).onFailure {
                        ensureActive()
                        routingError = it.message ?: tr("Не удалось применить правила", "Could not apply rules")
                        showBulletin(routingError!!, BulletinKind.ERROR)
                    }
                } finally {
                    applyingRoutes = false
                }
            }
        }
    }
    var appsLoading by mutableStateOf(false)
        private set

    val activeGroup: ServerGroup?
        get() = settings.groups.firstOrNull { it.id == selectedId }

    val selected: ProxyConfig?
        get() = resolveSavedServer(selectedId, servers, settings.groups)

    private fun reportMissingSelection() {
        showBulletin(
            tr(
                "Выбранный сервер исчез из списка. Выберите другой для следующего подключения.",
                "The selected server is no longer listed. Choose another before connecting again.",
            ),
            BulletinKind.ERROR,
        )
    }

    private fun updateSelection(id: String?) {
        if (id == selectedId) return
        selectedId = id
        container.store.saveSelectedId(id)
        if (id == null) reportMissingSelection()
    }

    val visibleServers: List<ProxyConfig>
        get() = servers.filter { settings.annotations[it.id]?.hidden != true }

    val orderedSubscriptions: List<Subscription>
        get() = subscriptions.filter { it.pinned } + subscriptions.filterNot { it.pinned }

    private fun tunnelOptions(
        logFile: String? = null,
        profile: AppSettings = settings,
        group: ServerGroup? = activeGroup,
    ): TunnelOptions =
        profile.toTunnelOptions(
            logFile = logFile,
            servers = servers,
            group = group,
            communityRules = community.communityRules(),
            geoAvailable = geoAvailable,
        )

    val coreAvailable: Boolean get() = container.vpn.coreAvailable

    var deviceId by mutableStateOf(container.subscriptions.deviceId)
        private set

    fun hwidFor(subscription: Subscription?): String? {
        val send = subscription?.sendHwid ?: settings.sendHwid
        if (!send) return null
        return subscription?.hwid?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: deviceId
    }

    fun regenerateDeviceId() {
        deviceId = container.subscriptions.regenerateDeviceId()
        showBulletin(tr("ID устройства обновлён", "Device ID updated"), BulletinKind.SUCCESS)
    }

    fun setDeviceId(raw: String): Boolean {
        val value = container.subscriptions.setDeviceId(raw) ?: return false
        deviceId = value
        return true
    }
    val coreVersion: String? get() = container.vpn.coreVersion

    fun autoConnectOnLaunch(status: VpnStatus) {
        if (!settings.autoConnect || manualTunnelAction || switchingBusy()) return
        if (selected == null) return
        val live = container.vpn.status.value
        if (live.isConnected || live.isPaused || live.isBusy) return
        if (status.phase != VpnPhase.DISCONNECTED && status.phase != VpnPhase.ERROR) return
        connect()
    }

    fun select(id: String, status: VpnStatus? = null) {
        val live = container.vpn.status.value
        if (id == selectedId || status?.isBusy == true || live.isBusy || switchingBusy()) return
        val server = resolveSavedServer(id, servers, settings.groups) ?: return reportMissingSelection()
        if (live.isConnected || live.isPaused) {
            switchTo(server)
        } else if (status?.isConnected != true && status?.isPaused != true) {
            updateSelection(id)
        }
    }

    private fun switchingBusy() = switchJob?.isActive == true || applyingRoutes || connectJob?.isActive == true

    private class PendingSwitch(val previous: String?, val id: String, val proposedGroup: ServerGroup?)

    // Protect the selection during the permission prompt as well as both
    // sides of a live switch. A refresh can change a node without changing its ID.
    private fun blocksSwitch(
        nodes: List<ProxyConfig> = servers,
        groups: List<ServerGroup> = settings.groups,
    ): Boolean {
        val pending = pendingSwitch
        val starting = selectedId?.takeIf { connectJob?.isActive == true }
        if (pending == null && starting == null) return false
        val proposed = pending?.proposedGroup
        val changed = listOfNotNull(pending?.previous, pending?.id, starting).any { id ->
            val old = settings.groups.firstOrNull { it.id == id }
            val new = groups.firstOrNull { it.id == id }
            old != new || old?.members(servers) != new?.members(nodes) ||
                resolveSavedServer(id, servers, settings.groups) != resolveSavedServer(id, nodes, groups)
        } || proposed?.members(servers) != proposed?.members(nodes)
        if (changed) showBulletin(waitForSwitch(), BulletinKind.INFO)
        return changed
    }

    private fun waitForSwitch() = tr(
        "Дождитесь переключения сервера и повторите действие.",
        "Wait for the server switch to finish and try again.",
    )

    private fun cancelSwitch() {
        pendingSwitch = null
        switchJob?.cancel()
        routingApplyPending = false
        routingApplyJob?.cancel()
    }

    private fun switchTo(target: ProxyConfig, proposedGroup: ServerGroup? = null) {
        if (!target.isUsable) {
            showBulletin(tr("Протокол недоступен", "Protocol is unavailable"), BulletinKind.ERROR)
            return
        }
        val pending = PendingSwitch(selectedId, target.id, proposedGroup)
        val before = container.store.loadSelectedId()
        val profile = if (proposedGroup == null) settings else settings.copy(
            groups = settings.groups.map { if (it.id == proposedGroup.id) proposedGroup else it },
        )
        val options = tunnelOptions(profile = profile, group = profile.groups.firstOrNull { it.id == target.id })
        // An earlier debounced settings apply is already represented by these options.
        routingApplyPending = false
        routingApplyJob?.cancel()
        manualTunnelAction = true
        pendingSwitch = pending
        bulletin = null
        switchJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ensureActive()
                val result: Result<Unit> = try {
                    container.vpn.reconnect(target, options)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                ensureActive()
                if (pendingSwitch !== pending || selectedId != pending.previous ||
                    container.store.loadSelectedId() != before
                ) return@launch
                if (result.isFailure) {
                    if (result.exceptionOrNull() !is CancellationException) {
                        showBulletin(tr("Не удалось переключить сервер", "Could not switch server"), BulletinKind.ERROR)
                    }
                    return@launch
                }
                val phase = container.vpn.status.value.phase
                if (phase == VpnPhase.DISCONNECTED || phase == VpnPhase.ERROR) return@launch
                if (resolveSavedServer(target.id, servers, profile.groups) != target) {
                    reportMissingSelection()
                    return@launch
                }
                pendingSwitch = null
                if (proposedGroup != null) {
                    // Merge into the latest settings. This group is already in
                    // the confirmed profile, so do not request another reload.
                    settings = settings.copy(groups = settings.groups.map {
                        if (it.id == proposedGroup.id) proposedGroup else it
                    })
                    container.settings.save(settings)
                }
                updateSelection(target.id)
            } finally {
                if (pendingSwitch === pending) {
                    pendingSwitch = null
                    // The service owns rollback. A deferred settings refresh
                    // must not issue its own reconnect to the old selection.
                    routingApplyPending = false
                    routingApplyJob?.cancel()
                }
            }
        }
    }

    val sharing get() = container.sharing
    val statsStore get() = container.stats
    val supportsAppIconSwitch get() = container.supportsAppIconSwitch

    var cachedWeeklyStats by mutableStateOf(dev.local.veil.core.WeeklyStats())
        private set
    var cachedLiveStats by mutableStateOf<dev.local.veil.core.CoreLiveStats?>(null)
        private set

    fun updateCachedStats(weekly: dev.local.veil.core.WeeklyStats, live: dev.local.veil.core.CoreLiveStats?) {
        cachedWeeklyStats = weekly
        cachedLiveStats = live
    }

    var packetLossResult by mutableStateOf<dev.local.veil.core.PacketLossProbeResult?>(null)
        private set
    var probingPacketLoss by mutableStateOf(false)
        private set
    private var packetLossJob: Job? = null

    fun selectAppIcon(style: dev.local.veil.core.AppIconStyle) {
        if (settings.appIcon == style) return
        saveSettings(settings.copy(appIcon = style))
        container.applyAppIcon(style)
        showBulletin(tr("Иконка обновлена", "App icon updated"), BulletinKind.SUCCESS)
    }

    fun runPacketLossProbe(server: ProxyConfig? = selected) {
        if (server == null || server.isPlaceholder) {
            showBulletin(tr("Сначала выберите сервер", "Select a server first"), BulletinKind.INFO)
            return
        }
        if (probingPacketLoss) return
        probingPacketLoss = true
        packetLossJob?.cancel()
        packetLossJob = scope.launch {
            try {
                val attempts = 5
                var received = 0
                var sumMs = 0
                val options = tunnelOptions()
                val req = ProxyPingRequest(
                    url = settings.pingUrl.trim().ifEmpty { ProxyPingRequest.DEFAULT.url },
                    method = if (settings.pingMode == PingMode.PROXY_HEAD) {
                        dev.local.veil.core.ProxyPingMethod.HEAD
                    } else {
                        dev.local.veil.core.ProxyPingMethod.GET
                    },
                )
                repeat(attempts) {
                    ensureActive()
                    val ms = if (container.vpn.coreAvailable && settings.pingMode != PingMode.TCP && settings.pingMode != PingMode.ICMP) {
                        container.vpn.realPing(server, options, req, timeoutMs = 4000)
                    } else if (settings.pingMode == PingMode.ICMP) {
                        container.pinger.icmp(server, timeoutMs = 3000)
                    } else {
                        container.pinger.ping(server, timeoutMs = 3000)
                    }
                    if (ms != null) {
                        received++
                        sumMs += ms
                    }
                    kotlinx.coroutines.delay(150)
                }
                packetLossResult = dev.local.veil.core.PacketLossProbeResult(
                    sent = attempts,
                    received = received,
                    avgPingMs = if (received > 0) sumMs / received else null,
                    serverName = displayName(server),
                    timestamp = currentTimeMillis(),
                )
            } finally {
                probingPacketLoss = false
            }
        }
    }

    fun saveSettings(next: AppSettings) {
        if (settings.groups != next.groups && blocksSwitch(groups = next.groups)) return
        dev.local.veil.core.AppLog.event("Settings saved")
        val routingChanged = settings.routingFingerprint != next.routingFingerprint
        val languageChanged = settings.language != next.language
        settings = next
        container.settings.save(next)
        syncUserAgent(next)
        if (languageChanged) syncCoreLanguage(next.language)
        ensureGeo()
        if (routingChanged) applyRouting()
    }

    fun saveRouting(preset: RoutingPreset, rules: List<RoutingRule>, blockAds: Boolean) {
        saveSettings(settings.copy(routingPreset = preset, customRules = rules, blockAds = blockAds))
    }

    fun saveDns(dns: DnsSettings) {
        saveSettings(settings.copy(dnsSettings = dns))
    }

    fun moveSubscription(url: String, delta: Int) {
        val list = subscriptions.toMutableList()
        val index = list.indexOfFirst { it.url == url }
        val target = index + delta
        if (index < 0 || target !in list.indices) return
        val item = list.removeAt(index)
        list.add(target, item)
        subscriptions = list
        container.store.saveSubscriptions(list)
    }

    fun saveGroups(groups: List<ServerGroup>) {
        saveSettings(settings.copy(groups = groups))
        updateSelection(selected?.id)
    }

    fun upsertGroup(group: ServerGroup) {
        val next = settings.groups.toMutableList()
        val index = next.indexOfFirst { it.id == group.id }
        if (index >= 0 && next[index] == group) return
        if (index >= 0 && selectedId == group.id) {
            val status = container.vpn.status.value
            if (status.isBusy || switchingBusy()) return
            if (status.isConnected || status.isPaused) {
                val target = group.representative(servers) ?: return reportMissingSelection()
                switchTo(target, group)
                return
            }
        }
        if (index >= 0) next[index] = group else next += group
        saveGroups(next)
    }

    fun selectGroupMember(groupId: String, serverId: String) {
        val group = settings.groups.firstOrNull { it.id == groupId } ?: return
        if (group.kind != GroupKind.SELECTOR) return
        if (group.members(servers).none { it.id == serverId }) return reportMissingSelection()
        upsertGroup(group.copy(selectedId = serverId))
    }

    fun removeGroup(id: String) {
        saveGroups(settings.groups.filterNot { it.id == id })
    }

    fun annotationFor(serverId: String): NodeAnnotation =
        settings.annotations[serverId] ?: NodeAnnotation()

    fun displayName(server: ProxyConfig): String =
        annotationFor(server.id).nameOverride.ifBlank { server.name }

    fun toggleFavorite(serverId: String) {
        val annotation = annotationFor(serverId)
        saveAnnotation(serverId, annotation.copy(pinned = !annotation.pinned))
    }

    fun saveAnnotation(serverId: String, annotation: NodeAnnotation) {
        val next = settings.annotations.toMutableMap()
        if (annotation == NodeAnnotation()) next.remove(serverId) else next[serverId] = annotation
        saveSettings(settings.copy(annotations = next))
    }

    fun setHidden(serverId: String, hidden: Boolean) {
        saveAnnotation(serverId, annotationFor(serverId).copy(hidden = hidden))
    }

    fun ensureGeo() {
        if (settings.needsGeoAssets && !geoAvailable && !geoBusy && !geoAutoFailed) downloadGeo()
    }

    private var geoAutoFailed = false

    fun downloadGeo() {
        if (geoBusy) return
        geoBusy = true
        geoError = null
        geoProgress = null
        geoAutoFailed = false
        val requested = settings
        scope.launch {
            try {
            container.geo.downloadWithProgress(requested.geoSource, requested.customGeoipUrl, requested.customGeositeUrl) { progress ->
                scope.launch { geoProgress = progress }
            }
                .onSuccess {
                    geoAvailable = container.geo.hasAssets
                    applyRouting()
                }
                .onFailure { error ->
                    geoAutoFailed = true
                    geoError = error.message ?: tr("Не удалось скачать базу правил", "Could not download the rule database")
                    showBulletin(geoError!!, BulletinKind.ERROR)
                }
            } finally {
                geoBusy = false
                geoAvailable = container.geo.hasAssets
            }
        }
    }

    fun dismissBulletin(id: Long? = null) {
        if (id == null || bulletin?.id == id) bulletin = null
    }

    private var bulletinSeq = 0L

    fun showBulletin(
        text: String,
        kind: BulletinKind = BulletinKind.INFO,
        subscriptionRefresh: Boolean = false,
    ) {
        bulletin = Bulletin(++bulletinSeq, text, kind, subscriptionRefresh)
    }

    fun clearError() = container.vpn.clearError()

    fun loadApps() {
        if (apps.isNotEmpty() || appsLoading) return
        appsLoading = true
        scope.launch {
            apps = runCatching { container.packages.installedApps() }.getOrDefault(emptyList())
            appsLoading = false
        }
    }

    fun setSplitMode(mode: SplitMode) {
        saveSettings(settings.copy(splitMode = mode))
    }

    private val iconCache = androidx.collection.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(120)
    private val missingIcons = HashSet<String>()

    fun hasCachedIcon(packageName: String): Boolean =
        iconCache[packageName] != null || packageName in missingIcons

    fun cachedIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? = iconCache[packageName]

    suspend fun appIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? {
        iconCache[packageName]?.let { return it }
        if (packageName in missingIcons) return null
        val icon = runCatching { container.packages.icon(packageName) }.getOrNull()
        if (icon != null) iconCache.put(packageName, icon) else missingIcons.add(packageName)
        return icon
    }

    fun clearSplitPackages() {
        saveSettings(settings.copy(splitPackages = emptySet()))
    }

    private var splitSnapshot: Pair<SplitMode, Set<String>>? = null

    fun beginSplitEdit() {
        splitSnapshot = settings.splitMode to settings.splitPackages
    }

    fun finishSplitEdit() {
        val before = splitSnapshot ?: return
        splitSnapshot = null
        if (before == (settings.splitMode to settings.splitPackages)) return
        if (!container.vpn.status.value.isConnected && pendingSwitch == null && !applyingRoutes) return
        if (settings.splitMode == SplitMode.INCLUDE && settings.splitPackages.isEmpty()) {
            showBulletin(tr("Режим «Только»: выберите хотя бы одно приложение", "“Only” mode: select at least one app"), BulletinKind.ERROR)
            return
        }
        if (pendingSwitch != null || applyingRoutes) return applyRouting()
        if (switchingBusy()) return
        val server = selected ?: return
        showBulletin(tr("Применяем раздельный туннель…", "Applying split tunneling…"), BulletinKind.INFO)
        switchJob = scope.launch {
            container.vpn.reconnect(server, tunnelOptions()).onFailure {
                ensureActive()
                showBulletin(it.message ?: tr("Не удалось применить раздельный туннель", "Could not apply split tunneling"), BulletinKind.ERROR)
            }
        }
    }

    fun toggleSplitPackage(packageName: String) {
        val next = if (packageName in settings.splitPackages) {
            settings.splitPackages - packageName
        } else {
            settings.splitPackages + packageName
        }
        saveSettings(settings.copy(splitPackages = next))
    }

    suspend fun submitAdd(input: String, name: String = ""): String? {
        val text = input.trim()
        Pairing.parse(text)?.let {
            pendingPairing = it
            return null
        }
        return when (val kind = AddInput.classify(text)) {
            is AddInput.Kind.Subscription -> {
                operationBusy = true
                bulletin = null
                try { fetchAndAdd(kind.url, name.trim()) }
                finally { operationBusy = false }
            }
            is AddInput.Kind.Servers -> applyBody(kind.body, source = null, usage = null)
            is AddInput.Kind.Invalid -> tr("Это не ссылка и не адрес подписки", "Not a link or subscription URL")
            AddInput.Kind.Empty -> null
        }
    }

    private val serverSaveMutex = Mutex()

    private fun saveServersAsync(snapshot: List<ProxyConfig>) {
        scope.launch(Dispatchers.IO) {
            serverSaveMutex.withLock { container.store.save(snapshot) }
        }
    }

    fun addInput(input: String) {
        val text = input.trim()

        Pairing.parse(text)?.let {
            pendingPairing = it
            return
        }
        when (val kind = AddInput.classify(text)) {
            is AddInput.Kind.Subscription -> addSubscription(kind.url)
            is AddInput.Kind.Servers -> applyBody(kind.body, source = null, usage = null)
            else -> applyBody(SubscriptionPayload.classify(text), source = null, usage = null)
        }
    }

    private fun addSubscription(url: String) {
        scope.launch {
            operationBusy = true
            bulletin = null
            try { fetchAndAdd(url) }
            finally { operationBusy = false }
        }
    }

    fun needsRedirectReview(url: String): Boolean = redirectReview[url] == true

    private fun invalidateSource(url: String) {
        sourceRequests.remove(url)
        subscriptionRefreshJobs.remove(url)?.cancel()
        redirectReview.remove(url)
        redirects.cancel(url)
    }

    fun revokeRedirects(url: String) {
        invalidateSource(url)
        updateSubscription(url) { it.copy(approvedOrigins = emptyList()) }
        showBulletin(tr("Разрешения отозваны", "Permissions revoked"), BulletinKind.INFO)
    }

    // Incoming links can arrive before disk restore. Wait for the stored
    // consent and per-source device policy before preparing the first request.
    private suspend fun fetchAndAdd(
        url: String,
        name: String = "",
        refreshing: Boolean = false,
        automatic: Boolean = false,
    ): String? {
        if (!sourcesReady.await()) return storageError()
        val existing = subscriptions.firstOrNull { it.url == url }
        val changed = tr("Источник изменился. Повторите загрузку.", "Source changed. Retry the download.")
        if (refreshing && existing == null) return changed
        if (url in sourceRequests) return tr("Загрузка уже идёт", "Download in progress")
        if (automatic && (needsRedirectReview(url) || existing?.autoUpdate != true || settings.autoRefreshHours <= 0)) {
            return changed
        }

        val hwid = hwidFor(existing)
        val agent = settings.userAgent
        val preset = settings.spoofPreset
        val request = SubscriptionRedirect(url, existing?.approvedOrigins.orEmpty(), automatic)
        sourceRequests[url] = request
        fun current(): Boolean {
            val live = subscriptions.firstOrNull { it.url == url }
            return sourceRequests[url] === request && (live == null) == (existing == null) &&
                hwidFor(live) == hwid && live?.userAgent == existing?.userAgent &&
                settings.spoofPreset == preset && settings.userAgent == agent &&
                live?.approvedOrigins == existing?.approvedOrigins &&
                (!automatic || (live?.autoUpdate == true && settings.autoRefreshHours > 0))
        }
        try {
            val result = container.subscriptions.fetch(url, existing?.userAgent, hwid) { from, to ->
                withContext(Dispatchers.Main.immediate) {
                    request.allow(from, to, ::current) { origin, destination ->
                        redirects.ask(origin, destination, url)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!current()) return changed
            val fetched = result.getOrThrow()
            val parsed = withContext(Dispatchers.Default) { SubscriptionPayload.classify(fetched.body) }
            currentCoroutineContext().ensureActive()
            if (!current()) return changed
            if (parsed !is SubscriptionPayload.Body.Ok || parsed.nodes.isEmpty()) {
                val message = tr("В ответе нет подходящих серверов.", "No usable servers in the response.")
                showBulletin(message, BulletinKind.ERROR, subscriptionRefresh = refreshing)
                return message
            }
            redirectReview.remove(url)
            // New grants are persisted in the same store write as the nodes'
            // source metadata, only after a response was successfully parsed.
            return applyBody(
                parsed, source = url, replaceSource = refreshing || existing != null,
                usage = fetched.usage, fetched = fetched, name = name,
                approvals = request.decisions(),
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!current()) return changed
            if (request.needsReview && existing != null) redirectReview[url] = true
            // Network and parser exception strings can contain a complete link.
            val message = when ((error as? RedirectFailure)?.reason) {
                RedirectFailure.Reason.DENIED -> tr(
                    "Переход не разрешён. Обновите подписку вручную, чтобы проверить адрес.",
                    "Redirect paused. Refresh the subscription manually to review the address.",
                )
                RedirectFailure.Reason.TOO_MANY -> tr(
                    "Загрузка остановлена после пяти перенаправлений.",
                    "Download stopped after five redirects.",
                )
                RedirectFailure.Reason.UNSAFE -> tr(
                    "Небезопасный адрес подписки или перенаправление.",
                    "Unsafe subscription address or redirect.",
                )
                null -> if (error is SubscriptionTooLarge) {
                    tr("Подписка больше 16 МиБ.", "Subscription exceeds 16 MiB.")
                } else {
                    tr("Не удалось загрузить подписку. Проверьте ссылку и сеть.",
                       "Could not load subscription. Check the link and connection.")
                }
            }
            showBulletin(message, BulletinKind.ERROR, subscriptionRefresh = refreshing)
            return message
        } finally {
            if (sourceRequests[url] === request) sourceRequests.remove(url)
        }
    }

    fun updateSubscription(url: String, transform: (Subscription) -> Subscription) {
        subscriptions = subscriptions.map { if (it.url == url) transform(it) else it }
        container.store.saveSubscriptions(subscriptions)
    }

    fun duplicateToManual(server: ProxyConfig) {
        val copy = server.copy(id = newId(), source = null, name = server.name + tr(" (копия)", " (copy)"))
        if (blocksSwitch(nodes = servers + copy)) return
        servers = servers + copy
        saveServersAsync(servers)
        showBulletin(tr("Копия добавлена во «Вручную»", "Copy added to Manual"), BulletinKind.SUCCESS)
    }

    sealed interface NodeCheck {
        data object Ok : NodeCheck

        data class Failed(val message: String) : NodeCheck

        data object Unavailable : NodeCheck
    }

    suspend fun checkNode(node: ProxyConfig): NodeCheck {
        dev.local.veil.core.NodeRepresentation.missingCredential(node)?.let { (ru, en) ->
            return NodeCheck.Failed(tr(ru, en))
        }
        val result = withContext(Dispatchers.Default) { container.checkNodeConfig(node) } ?: return NodeCheck.Unavailable
        return result.fold(
            onSuccess = { NodeCheck.Ok },
            onFailure = { NodeCheck.Failed(it.message ?: it.toString()) },
        )
    }

    fun replaceServer(node: ProxyConfig) {
        val next = servers.map { if (it.id == node.id) node else it }
        if (blocksSwitch(nodes = next)) return
        servers = next
        saveServersAsync(servers)
    }

    val isTv: Boolean = container.transfer.isTelevision

    var pendingPairing by mutableStateOf<String?>(null)
        private set

    fun dismissTransfer() {
        pendingPairing = null
    }

    sealed interface TransferProgress {
        data class Sending(val subscriptions: Int, val servers: Int) : TransferProgress
        data class Receiving(val done: Int, val total: Int) : TransferProgress
        data class Finished(val ok: Boolean, val title: String, val message: String) : TransferProgress
    }

    var transferProgress by mutableStateOf<TransferProgress?>(null)
        private set

    fun closeTransferProgress() {
        if (transferProgress is TransferProgress.Finished) transferProgress = null
    }

    fun startReceiving(): ReceiveSession? = container.transfer.startReceiving { receiveTransfer(it) }

    fun receiveTransfer(payload: TransferPayload) {
        scope.launch {
            operationBusy = true
            bulletin = null
            val before = servers.size
            val urls = payload.subscriptions.filter { it.startsWith("http://") || it.startsWith("https://") }
            transferProgress = TransferProgress.Receiving(done = 0, total = urls.size)
            var failed = 0
            urls.forEachIndexed { index, url ->
                if (fetchAndAdd(url) != null) failed++
                transferProgress = TransferProgress.Receiving(done = index + 1, total = urls.size)
            }
            if (payload.servers.isNotEmpty()) {
                applyBody(
                    SubscriptionPayload.classify(payload.servers.joinToString("\n")),
                    source = null,
                    usage = null,
                )
            }
            operationBusy = false
            val added = servers.size - before
            transferProgress = TransferProgress.Finished(
                ok = failed < urls.size || added > 0,
                title = tr("Подписки получены", "Subscriptions received"),
                message = tr("Подписок: ${urls.size - failed}, новых серверов: $added.", "Subscriptions: ${urls.size - failed}, new servers: $added.") +
                    if (failed > 0) tr(" Не загрузилось: $failed — обновите их позже.", " Failed to load: $failed — refresh them later.") else "",
            )
        }
    }

    fun confirmTransfer(subscriptionUrls: Set<String>, manualServers: Boolean) {
        val address = pendingPairing ?: return
        pendingPairing = null
        val payload = TransferPayload(
            subscriptions = subscriptions.map { it.url }.filter { it in subscriptionUrls },
            servers = if (manualServers) servers.filter { it.source == null }.mapNotNull { ShareLink.encode(it) } else emptyList(),
        )
        if (payload.isEmpty) {
            showBulletin(tr("Нечего отправлять: добавьте подписку или сервер", "Nothing to send: add a subscription or server"), BulletinKind.ERROR)
            return
        }
        scope.launch {
            operationBusy = true
            transferProgress = TransferProgress.Sending(payload.subscriptions.size, payload.servers.size)
            container.transfer.send(address, payload)
                .onSuccess {
                    transferProgress = TransferProgress.Finished(
                        ok = true,
                        title = tr("Отправлено", "Sent"),
                        message = tr(
                            "Подписок: ${payload.subscriptions.size}, серверов: ${payload.servers.size}. Приставка сейчас их загрузит — посмотрите на телевизор.",
                            "Subscriptions: ${payload.subscriptions.size}, servers: ${payload.servers.size}. The TV box is loading them now — check the TV.",
                        ),
                    )
                }
                .onFailure {
                    transferProgress = TransferProgress.Finished(
                        ok = false,
                        title = tr("Не удалось отправить", "Could not send"),
                        message = it.message ?: tr("Проверьте, что телефон и приставка в одной сети Wi-Fi.", "Make sure the phone and the TV box are on the same Wi-Fi."),
                    )
                }
            operationBusy = false
        }
    }

    fun linkFor(server: ProxyConfig): String? = ShareLink.encode(server)

    fun share(text: String) = container.transfer.shareText(text)

    fun refreshSubscription(subscription: Subscription, automatic: Boolean = false) {
        val url = subscription.url
        if (url in subscriptionRefreshJobs || url in sourceRequests || subscriptions.none { it.url == url }) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            bulletin = null
            try {
                fetchAndAdd(url, refreshing = true, automatic = automatic)
            } finally {
                if (subscriptionRefreshJobs[url] === coroutineContext[Job]) {
                    subscriptionRefreshJobs.remove(url)
                }
            }
        }
        subscriptionRefreshJobs[url] = job
        job.start()
    }

    fun refreshAll() {
        subscriptions.forEach { refreshSubscription(it) }
    }

    fun removeSubscription(subscription: Subscription) {
        val url = subscription.url
        val status = container.vpn.status.value
        val starting = connectJob?.isActive == true
        val selectedProfileUsesSubscription = selected?.source == url || activeGroup?.let { group ->
            group.source == url || ((starting || group.kind == GroupKind.URLTEST) &&
                group.members(servers).any { it.source == url })
        } == true
        val pendingConnection = starting || switchJob?.isActive == true
        val disconnect = url in status.profileSubscriptionUrls ||
            (selectedProfileUsesSubscription && (pendingConnection || status.isBusy))

        val next = servers.filterNot { it.source == url }
        val groups = settings.groups.filterNot { it.source == url }
        // Explicit source removal cancels a pending start before the edit guard.
        // A late permission result must not use a deleted profile.
        if (disconnect) connectJob?.cancel()
        if (blocksSwitch(next, groups)) return
        invalidateSource(url)
        saveSettings(settings.copy(groups = groups))
        servers = next
        subscriptions = subscriptions.filterNot { it.url == url }
        saveServersAsync(servers)
        container.store.saveSubscriptions(subscriptions)
        updateSelection(selected?.id)
        if (disconnect) {
            cancelSwitch()
            scope.launch { container.vpn.disconnect() }
        }
    }

    private fun applyBody(
        body: SubscriptionPayload.Body,
        source: String?,
        replaceSource: Boolean = false,
        usage: SubscriptionUsage? = null,
        fetched: SubscriptionFetch? = null,
        name: String = "",
        approvals: List<String> = emptyList(),
    ): String? {
        if (body is SubscriptionPayload.Body.Failure) {
            showBulletin(body.message, BulletinKind.ERROR, subscriptionRefresh = replaceSource)
            return body.message
        }
        body as SubscriptionPayload.Body.Ok

        val next = dev.local.veil.core.mergeImportedNodes(servers, body.nodes, source, replaceSource)
        val previousIds = servers.mapTo(HashSet()) { it.id }
        val added = next.count { it.id !in previousIds }

        val groups = if (body.format == SubscriptionPayload.Format.MIHOMO || (replaceSource && source != null)) {
            dev.local.veil.core.mergeImportedGroups(settings.groups, body.groups, source, body.nodes, next)
        } else settings.groups
        if (blocksSwitch(next, groups)) return waitForSwitch()
        servers = next
        saveServersAsync(next)
        if (groups != settings.groups) saveSettings(settings.copy(groups = groups))

        if (source != null) {
            val existing = subscriptions.firstOrNull { it.url == source }
            fun clean(value: String?): String? =
                value?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("base64:", ignoreCase = true) }
            val base0 = existing ?: Subscription(url = source)
            val entry = base0.copy(
                url = source,
                title = clean(fetched?.title)
                    ?: clean(existing?.title)?.takeUnless { it == source.substringAfter("://").substringBefore('/') }
                    ?: subscriptionHost(source),
                approvedOrigins = approvals,
                lastFetched = currentTimeMillis(),
                nodeCount = next.count { it.source == source },
                usedBytes = (usage?.used ?: existing?.usedBytes ?: 0L).takeIf { it > 0 } ?: 0L,
                totalBytes = usage?.total ?: existing?.totalBytes ?: 0L,
                expireAt = usage?.expireAt?.takeIf { it > 0 } ?: existing?.expireAt ?: 0L,
                description = clean(fetched?.description)
                    ?: clean(existing?.description).orEmpty(),
                supportUrl = fetched?.supportUrl?.takeIf { it.isNotBlank() }
                    ?: existing?.supportUrl.orEmpty(),
                webUrl = fetched?.webUrl?.takeIf { it.isNotBlank() }
                    ?: existing?.webUrl.orEmpty(),
                name = name.ifBlank { existing?.name.orEmpty() },
                lastFormat = body.format.label,
                skipped = body.skipped,
            )

            subscriptions = if (existing != null) {
                subscriptions.map { if (it.url == source) entry else it }
            } else {
                subscriptions + entry
            }
            container.store.saveSubscriptions(subscriptions)
        }

        showBulletin(when {
            added > 0 -> buildString {
                append(body.format.label).append(": +").append(added)
                if (body.skipped.isNotEmpty()) append(" · ").append(dev.local.veil.core.sourceLabel(body.skipped.first(), tr("Запись пропущена", "Entry skipped")))
            }
            source != null -> {
                val count = next.count { it.source == source }
                tr("Подписка обновлена · $count нод", "Subscription refreshed · $count servers")
            }
            else -> tr("Новых серверов нет — эти уже добавлены", "No new servers — these are already added")
        }, if (source != null) BulletinKind.SUCCESS else BulletinKind.INFO, subscriptionRefresh = replaceSource)
        updateSelection(selectionAfterImport(selectedId, next, settings.groups, previousIds.isEmpty(), replaceSource))
        if (!replaceSource) operationBusy = false
        return null
    }

    fun toggleTunnel(status: VpnStatus) {
        manualTunnelAction = true
        if (pendingSwitch != null || status.isConnected || (status.isBusy && status.reconnecting)) {
            cancelSwitch()
            connectJob?.cancel()
            scope.launch { container.vpn.disconnect() }
        } else if (!status.isBusy) {
            connect()
        }
    }

    private fun connect() {
        dev.local.veil.core.AppLog.event("Connection requested")
        if (connectJob?.isActive == true) return
        val server = selected
        if (server == null) {
            val prompt = if (servers.isEmpty()) tr("Сначала добавьте сервер", "Add a server first")
                else tr("Выберите сервер для подключения", "Choose a server to connect")
            showBulletin(prompt, BulletinKind.ERROR)
            return
        }
        if (!server.isUsable) {
            showBulletin(tr("Протокол ${server.proto.wire} недоступен", "Protocol ${server.proto.wire} is unavailable"), BulletinKind.ERROR)
            return
        }
        if (!coreAvailable) {
            showBulletin(tr("veil-core недоступно в этой сборке", "veil-core is unavailable in this build"), BulletinKind.ERROR)
            return
        }
        if (settings.splitMode == SplitMode.INCLUDE && settings.splitPackages.isEmpty()) {
            showBulletin(tr("Режим «Только»: выберите приложения в разделе «Раздельный туннель»", "“Only” mode: choose apps in “Split tunneling”"), BulletinKind.ERROR)
            return
        }
        bulletin = null
        connectJob = scope.launch {
            val options = tunnelOptions()

            val target = server
            container.vpn.connect(target, options).onFailure {
                ensureActive()
                showBulletin(it.message ?: tr("Не удалось подключиться", "Could not connect"), BulletinKind.ERROR)
            }
        }
    }

    fun checkConnection() {
        val server = selected
        if (server == null) {
            showBulletin(tr("Сначала выберите сервер", "Select a server first"), BulletinKind.ERROR)
            return
        }
        val mode = settings.pingMode
        val url = settings.pingUrl
        val request = ProxyPingRequest.from(mode, url) ?: ProxyPingRequest.DEFAULT
        scope.launch {
            checking = true
            checkingServer = server
            val tcp: Int?
            val real: Int?
            try {
                val options = tunnelOptions()
                if (container.vpn.coreAvailable) {
                    var tcpResult: Int? = null
                    container.vpn.pingBatch(listOf(server), PingMode.TCP, options, timeoutMs = 4000) { _, ms -> tcpResult = ms }
                    tcp = tcpResult
                    real = container.vpn.realPing(server, options, request, timeoutMs = 6000)
                } else {
                    tcp = withContext(Dispatchers.IO) { container.pinger.ping(server, timeoutMs = 4000) }
                    real = null
                }
            } finally {
                checking = false
                checkingServer = null
            }
            when {
                real != null -> {
                    if (mode.usesProxy && settings.pingMode == mode && settings.pingUrl == url) ping.record(server.id, real)
                    val tcpPart = tcp?.let { tr(" · TCP $it мс", " · TCP $it ms") }.orEmpty()
                    showBulletin(
                        tr(
                            "«${server.name}» отвечает · Proxy ${request.method} $real мс$tcpPart",
                            "“${server.name}” responds · Proxy ${request.method} $real ms$tcpPart",
                        ),
                        BulletinKind.SUCCESS,
                    )
                }
                tcp != null -> {
                    if (settings.pingMode == PingMode.TCP) ping.record(server.id, tcp)
                    val note = if (container.vpn.coreAvailable) {
                        tr("порт открыт ($tcp мс), но через узел трафик не идёт", "port is open ($tcp ms), but traffic does not pass through the server")
                    } else {
                        tr("порт открыт · TCP $tcp мс", "port open · TCP $tcp ms")
                    }
                    showBulletin("«${server.name}»: $note", if (container.vpn.coreAvailable) BulletinKind.ERROR else BulletinKind.SUCCESS)
                }
                else -> showBulletin(tr("«${server.name}» не отвечает", "“${server.name}” is not responding"), BulletinKind.ERROR)
            }
        }
    }

    fun removeServer(id: String) {
        removeServers(setOf(id))
    }

    fun removeServers(ids: Set<String>) {
        if (ids.isEmpty()) return
        val next = servers.filterNot { it.id in ids }
        if (next.size == servers.size || blocksSwitch(nodes = next)) return
        servers = next
        saveServersAsync(next)
        updateSelection(selected?.id)
    }
}

enum class BulletinKind { INFO, SUCCESS, ERROR }

data class Bulletin(
    val id: Long,
    val text: String,
    val kind: BulletinKind,
    val subscriptionRefresh: Boolean = false,
)

expect fun currentTimeMillis(): Long
