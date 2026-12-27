package dev.local.veil.platform

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import dev.local.veil.R
import dev.local.veil.ui.tr
import dev.local.veil.controls.VeilVpnWidget
import dev.local.veil.core.ProxyConfig
import dev.local.veil.core.SplitMode
import dev.local.veil.core.TunnelOptions
import dev.local.veil.core.TunAddress
import dev.local.veil.core.coreInput
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class VeilVpnService : VpnService() {

    companion object {
        private const val EXTRA_RELOAD_ID = "reload_id"
        private val tickets = ReloadTickets<ReloadRequest>()
        private val operations = TunnelTransactions()
        internal val revision: Long get() = operations.revision

        private const val ACTION_FAVORITE = "io.github.eg5or.northwake.android.FAVORITE"
        private const val EXTRA_FAVORITE = "favorite"
        private const val ACTION_CONNECT_SELECTED = "io.github.eg5or.northwake.android.CONNECT_SELECTED"
        const val ACTION_START = "io.github.eg5or.northwake.android.START"
        const val ACTION_STOP = "io.github.eg5or.northwake.android.STOP"
        const val ACTION_RELOAD = "io.github.eg5or.northwake.android.RELOAD"
        const val ACTION_PAUSE = "io.github.eg5or.northwake.android.PAUSE"
        const val ACTION_UPDATE_NOTIFICATION = "io.github.eg5or.northwake.android.UPDATE_NOTIFICATION"
        const val ACTION_DISMISS_NOTIFICATION = "io.github.eg5or.northwake.android.DISMISS_NOTIFICATION"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_MTU = "mtu"
        const val EXTRA_IPV6 = "ipv6"
        const val EXTRA_DNS = "dns"
        const val EXTRA_GEO = "geo"
        const val EXTRA_SERVER = "server"
        private const val EXTRA_SUBSCRIPTION_URLS = "subscription_urls"
        const val EXTRA_SPLIT_MODE = "split_mode"
        const val EXTRA_SPLIT_PACKAGES = "split_packages"
        const val EXTRA_LIVE_NOTIFICATION = "live_notification"
        const val EXTRA_FAKE_DNS = "fake_dns"
        const val EXTRA_TCP_STACK = "tcp_stack"
        const val EXTRA_SERVER_DNS = "server_dns"
        const val EXTRA_PROXY_ONLY = "proxy_only"
        const val EXTRA_PROXY_PORT = "proxy_port"
        const val EXTRA_RANDOM_LOCAL_PORT = "random_local_port"
        const val EXTRA_AUTO_RECONNECT = "auto_reconnect"
        const val EXTRA_KEEPALIVE = "keepalive"
        const val EXTRA_BACKGROUND = "background"
        const val EXTRA_PROXY_HOSTS = "proxy_hosts"
        const val EXTRA_CHAIN_CONFIG = "chain_config"
        const val EXTRA_CHAIN_PROFILE = "chain_profile"
        const val EXTRA_BOOTSTRAP_HOSTS = "bootstrap_hosts"

        private val _status = MutableStateFlow(VpnStatus())
        val status: StateFlow<VpnStatus> = _status.asStateFlow()

        fun reset(context: Context) {
            publish(context, VpnStatus())
        }

        private fun publish(context: Context, next: VpnStatus) {
            val previous = _status.value
            _status.value = next
            if (previous != next) VeilVpnWidget.refresh(context)
        }

        internal fun switchFavorite(context: Context, id: String) {
            context.startService(Intent(context, VeilVpnService::class.java)
                .setAction(ACTION_FAVORITE).putExtra(EXTRA_FAVORITE, id))
        }

        internal fun toggleFromControl(context: Context) {
            val current = status.value
            if (current.isBusy) return
            if (current.isConnected) {
                stop(context)
                return
            }
            val intent = Intent(context, VeilVpnService::class.java).setAction(ACTION_CONNECT_SELECTED)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        }

        private fun Intent.putCoreExtras(
            options: TunnelOptions,
            serverId: String,
            bootstrapHostsJson: String,
        ) {
            putExtra(EXTRA_MTU, options.mtu)
            putExtra(EXTRA_IPV6, options.ipv6)
            putExtra(EXTRA_DNS, options.dnsServers.toTypedArray())
            putExtra(EXTRA_FAKE_DNS, options.fakeDns)
            putExtra(EXTRA_TCP_STACK, options.tcpStack.wire)
            putExtra(EXTRA_SERVER_DNS, options.serverDns)
            putExtra(EXTRA_PROXY_ONLY, options.proxyOnly)
            putExtra(EXTRA_PROXY_PORT, options.proxyPort)
            putExtra(EXTRA_RANDOM_LOCAL_PORT, options.randomLocalPort)
            putExtra(EXTRA_AUTO_RECONNECT, options.autoReconnect)
            putExtra(EXTRA_KEEPALIVE, options.keepalive)
            putExtra(EXTRA_BACKGROUND, options.balancerBackgroundProbes)
            putExtra(EXTRA_PROXY_HOSTS, options.proxyHosts.toTypedArray())
            putExtra(EXTRA_BOOTSTRAP_HOSTS, bootstrapHostsJson)
            val chain = options.chainServer?.takeIf { it.id != serverId }
            if (chain != null) {
                runCatching { chain.coreInput() }.getOrNull()?.let { input ->
                    val cfgStr = if (input is JsonPrimitive) input.content else input.toString()
                    putExtra(EXTRA_CHAIN_CONFIG, cfgStr)
                    putExtra(EXTRA_CHAIN_PROFILE, chain.id)
                }
            }
        }

        fun start(
            context: Context,
            configJson: String,
            serverId: String,
            serverName: String,
            subscriptionUrls: Set<String>,
            options: TunnelOptions,
            geoDirectory: String,
            splitMode: SplitMode = SplitMode.OFF,
            splitPackages: Set<String> = emptySet(),
            liveNotification: Boolean = false,
            bootstrapHostsJson: String = "{}",
        ) {
            val intent = Intent(context, VeilVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONFIG, configJson)
                putExtra(EXTRA_SERVER, serverName)
                putExtra(EXTRA_SUBSCRIPTION_URLS, subscriptionUrls.toTypedArray())
                putExtra(EXTRA_GEO, geoDirectory)
                putExtra(EXTRA_SPLIT_MODE, splitMode.name)
                putExtra(EXTRA_SPLIT_PACKAGES, splitPackages.toTypedArray())
                putExtra(EXTRA_LIVE_NOTIFICATION, liveNotification)
                putCoreExtras(options, serverId, bootstrapHostsJson)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        suspend fun reload(
            context: Context,
            configJson: String,
            serverId: String,
            serverName: String,
            subscriptionUrls: Set<String>,
            options: TunnelOptions? = null,
            splitMode: SplitMode? = null,
            splitPackages: Set<String>? = null,
            bootstrapHostsJson: String = "{}",
            expectedRevision: Long = revision,
        ) {
            check(expectedRevision == revision) { "VPN session changed" }
            val request = ReloadRequest(
                expectedRevision, configJson, serverId, serverName, subscriptionUrls.toSet(),
                options, splitMode, splitPackages?.toSet(), bootstrapHostsJson,
            )
            // The application and service live in the same process. Large profiles,
            // chain credentials and subscription URLs stay out of the reload Intent.
            tickets.await(request) { id ->
                val intent = Intent(context, VeilVpnService::class.java)
                    .setAction(ACTION_RELOAD).putExtra(EXTRA_RELOAD_ID, id)
                checkNotNull(context.startService(intent)) { "VPN service unavailable" }
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, VeilVpnService::class.java).apply { action = ACTION_STOP },
            )
        }

        fun togglePause(context: Context) {
            context.startService(
                Intent(context, VeilVpnService::class.java).apply { action = ACTION_PAUSE },
            )
        }

        fun updateNotification(context: Context, enabled: Boolean) {
            if (status.value.phase !in setOf(VpnPhase.CONNECTED, VpnPhase.PAUSED)) return
            context.startService(
                Intent(context, VeilVpnService::class.java).apply {
                    action = ACTION_UPDATE_NOTIFICATION
                    putExtra(EXTRA_LIVE_NOTIFICATION, enabled)
                },
            )
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var revoked = false
    private var profileJob: Job? = null
    private var reconnectJob: Job? = null
    private var profileSubscriptionUrls = emptySet<String>()

    private fun publish(next: VpnStatus) {
        publish(this, next.copy(profileSubscriptionUrls = profileSubscriptionUrls))
    }

    private var tun: ParcelFileDescriptor? = null
    private var geoDirectory: String = ""
    private val session = VpnSessionClock()

    private fun launchOptions(settings: TunnelParams): CoreLaunchOptions = CoreLaunchOptions(
        mtu = settings.mtu,
        ipv6 = settings.ipv6,
        geoDir = geoDirectory,
        fakeDns = settings.fakeDns,
        tcpStack = settings.tcpStack,
        serverDns = settings.serverDns,
        proxyOnly = settings.proxyOnly,
        proxyPort = settings.proxyPort,
        keepalive = settings.keepalive,
        background = settings.background,
        proxyHosts = settings.proxyHosts,
        chainConfig = settings.chainConfig,
        chainProfile = settings.chainProfile,
        bootstrapHostsJson = settings.bootstrapHostsJson,
    )

    // The Rust worker may signal its exit after reporting ready but before
    // Native.start returns. Its callback must never acquire VeilCore's JNI lock.
    @Volatile private var lastExitedTid: Int? = null

    private fun checkWorker() {
        val exited = lastExitedTid
        check(exited == null || !VeilCore.isCurrentThread(exited)) { "VPN worker exited" }
    }

    private fun startCore(configJson: String, settings: TunnelParams): Result<Unit> = runCatching {
        val fd = if (settings.proxyOnly) -1 else checkNotNull(tun) { "TUN не создан" }.fd
        lastExitedTid = null
        val profileId = VeilCore.start(this, fd, configJson, launchOptions(settings))
        checkWorker()
        dev.local.veil.sharing.AndroidInternetSharing.get(applicationContext).onCoreReady()
        session.started(profileId, System.currentTimeMillis())
    }

    private fun reconfigureCore(configJson: String, settings: TunnelParams): Result<Unit> = runCatching {
        checkWorker()
        val profileId = VeilCore.reconfigure(this, configJson, launchOptions(settings))
        checkWorker()
        session.started(profileId, System.currentTimeMillis())
    }

    private fun stopCore(reconnecting: Boolean = false) {
        dev.local.veil.sharing.AndroidInternetSharing.get(applicationContext).onCoreStopping(reconnecting)
        VeilCore.stop(reconnecting)
    }

    // Called on the Rust worker. Stop and join it from the service thread.
    @Suppress("UNUSED_PARAMETER")
    fun onCoreExit(tid: Int, reason: String) {
        lastExitedTid = tid
        serviceScope.launch {
            // Resolve exits against the committed profile, including a worker
            // that failed just as a background reconnect finished.
            val state = status.value
            if (state.reconnecting) reconnectJob?.join()
            else if (state.isBusy) profileJob?.join()
            if (revoked || !VeilCore.isCurrentThread(tid)) return@launch
            // Raw native errors may include addresses or an entire provider URL.
            val message = tr("Ядро VPN остановилось", "VPN engine stopped")
            val currentParams = params
            if (currentParams != null && currentParams.autoReconnect && !paused && lastConfig.isNotBlank()) {
                scheduleReconnect(message)
            } else {
                fail(message)
            }
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (reconnectJob?.isActive == true) return
        val token = revision
        val savedConfig = lastConfig
        val savedServer = activeServerName
        val savedParams = params ?: run { fail(reason); return }
        reconnectJob = serviceScope.launch {
            val delays = longArrayOf(2_000L, 4_000L, 8_000L, 12_000L, 15_000L)
            for (attempt in 1..delays.size) {
                if (paused || revoked || !operations.current(token)) return@launch
                publish(
                    VpnStatus(
                        phase = VpnPhase.CONNECTING,
                        serverName = savedServer,
                        message = reason,
                        reconnecting = true,
                        reconnectAttempt = attempt,
                    ),
                )
                notifyState()
                kotlinx.coroutines.delay(delays[attempt - 1])
                if (paused || revoked || !operations.current(token)) return@launch
                val ok = withContext(Dispatchers.IO) {
                    operations.run(token) {
                        runCatching {
                            restart(token, savedParams.withResolvedPort(), savedConfig)
                        }.isSuccess
                    }
                }
                if (ok == null || revoked || !operations.current(token)) return@launch
                if (ok) {
                    val activeParams = params ?: savedParams
                    publish(
                        VpnStatus(
                            phase = VpnPhase.CONNECTED,
                            serverName = savedServer,
                            coreVersion = VeilCore.version,
                            connectedSince = session.since,
                            proxyEndpoint = activeParams.proxyEndpoint,
                        ),
                    )
                    notifyState()
                    return@launch
                }
            }
            if (!revoked && operations.current(token)) fail(reason)
        }
    }

    private fun pickAvailableLocalPort(fallback: Int): Int {
        repeat(8) {
            val candidate = kotlin.random.Random.nextInt(10_240, 60_000)
            val free = runCatching {
                java.net.ServerSocket().use { socket ->
                    socket.reuseAddress = true
                    socket.bind(java.net.InetSocketAddress("127.0.0.1", candidate))
                }
            }.isSuccess
            if (free) return candidate
        }
        return runCatching { java.net.ServerSocket(0).use { it.localPort } }.getOrDefault(fallback)
    }

    private fun TunnelParams.withResolvedPort(): TunnelParams =
        if (proxyOnly && randomLocalPort) copy(proxyPort = pickAvailableLocalPort(proxyPort)) else this

    fun onServerFailing() {
        android.util.Log.w("VeilCore", "Server connection is failing")
        serviceScope.launch {
            val current = status.value
            if (current.isConnected && !current.serverFailing) {
                publish(current.copy(serverFailing = true))
                notifyState()
            }
        }
    }

    fun onKeepAlive(enabled: Boolean) {
        android.util.Log.d("VeilCore", "keepalive=$enabled")
    }

    fun ownerPackage(tcp: Boolean, source: String, sourcePort: Int, destination: String, destinationPort: Int): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val connectivity = getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        val uid = connectivity.getConnectionOwnerUid(
            if (tcp) android.system.OsConstants.IPPROTO_TCP else android.system.OsConstants.IPPROTO_UDP,
            java.net.InetSocketAddress(source, sourcePort), java.net.InetSocketAddress(destination, destinationPort),
        )
        return packageManager.getPackagesForUid(uid)?.firstOrNull()
    }

    private data class TunnelParams(
        val mtu: Int,
        val ipv6: Boolean,
        val dns: List<String>,
        val splitMode: SplitMode,
        val splitPackages: Set<String>,
        val fakeDns: Boolean = false,
        val tcpStack: String = "user",
        val serverDns: String = "auto",
        val proxyOnly: Boolean = false,
        val proxyPort: Int = 10808,
        val randomLocalPort: Boolean = false,
        val autoReconnect: Boolean = true,
        val keepalive: Boolean = false,
        val background: Boolean = false,
        val proxyHosts: List<String> = emptyList(),
        val chainConfig: String? = null,
        val chainProfile: String? = null,
        val bootstrapHostsJson: String = "{}",
    ) {
        fun requiresTunRestart(other: TunnelParams): Boolean =
            mtu != other.mtu ||
                ipv6 != other.ipv6 ||
                dns != other.dns ||
                splitMode != other.splitMode ||
                splitPackages != other.splitPackages ||
                proxyOnly != other.proxyOnly ||
                tcpStack != other.tcpStack ||
                (proxyOnly && (proxyPort != other.proxyPort || randomLocalPort != other.randomLocalPort))

        val proxyEndpoint: String? get() = if (proxyOnly) "127.0.0.1:$proxyPort" else null
    }

    @Volatile private var params: TunnelParams? = null

    private fun openTun(params: TunnelParams): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("Northwake")
            .setMtu(params.mtu)
            .addAddress(TunAddress.IPV4, TunAddress.IPV4_PREFIX)
            .addRoute("0.0.0.0", 0)

        if (params.ipv6) {
            builder.addAddress(TunAddress.IPV6, TunAddress.IPV6_PREFIX)
            builder.addRoute("::", 0)
        }

        params.dns.forEach { builder.addDnsServer(it) }

        val others = params.splitPackages.filter { it != packageName }
        when (params.splitMode) {
            SplitMode.OFF -> runCatching { builder.addDisallowedApplication(packageName) }
            SplitMode.EXCLUDE -> {
                runCatching { builder.addDisallowedApplication(packageName) }
                others.forEach { pkg -> runCatching { builder.addDisallowedApplication(pkg) } }
            }
            SplitMode.INCLUDE -> {
                val added = others.count { pkg -> runCatching { builder.addAllowedApplication(pkg) }.isSuccess }

                if (added == 0) {
                    throw IllegalStateException("Режим «Только»: не выбрано ни одного установленного приложения")
                }
            }
        }

        return builder.establish()
    }

    private var activeServerName: String = ""

    private var paused = false

    private var lastConfig: String = ""
    private var lastLiveNotification: Boolean = false
    private var notificationDismissed = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (revoked) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_DISMISS_NOTIFICATION || intent?.action == ACTION_UPDATE_NOTIFICATION) {
            if (lastConfig.isBlank()) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (intent.action == ACTION_DISMISS_NOTIFICATION) {
                notificationDismissed = true
            } else {
                lastLiveNotification = intent.getBooleanExtra(EXTRA_LIVE_NOTIFICATION, false)
                notificationDismissed = false
                notifyState()
            }
            return START_STICKY
        }

        if (intent?.action == ACTION_FAVORITE) {
            val current = status.value
            if (current.isConnected || current.isPaused) {
                intent.getStringExtra(EXTRA_FAVORITE)?.let { switchFavorite(it, current) }
            } else if (!current.isBusy) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CONNECT_SELECTED) {
            if (!status.value.isConnected && !status.value.isBusy) connectSavedProfile()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            teardown(resetStatus = true)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_PAUSE) {
            if (status.value.isPaused || status.value.isConnected) {
                profileJob?.cancel()
                cancelRecovery()
                val token = operations.advance()
                operations.run(token) { if (paused) resume() else pause() }
            } else if (!status.value.isBusy) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_RELOAD) {
            val id = intent.getStringExtra(EXTRA_RELOAD_ID)
            val request = id?.let { tickets.claim(it) }
            if (id != null && request != null) {
                val current = status.value
                if ((current.isConnected || current.isPaused || current.reconnecting) && operations.current(request.revision)) {
                    profileJob?.cancel()
                    // Enter try/finally before yielding. Stop or revoke must resolve the caller too.
                    profileJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        var response = Result.failure<Unit>(IllegalStateException("VPN session changed"))
                        try {
                            response = runCatching { reload(requestedProfile(request)) }
                        } finally {
                            tickets.finish(id, response)
                        }
                    }
                } else {
                    tickets.finish(id, Result.failure(IllegalStateException("VPN session changed")))
                }
            }
            if (params == null && !status.value.isBusy) stopSelf(startId)
            return START_NOT_STICKY
        }

        cancelRecovery()
        operations.advance()
        profileJob?.cancel()
        notificationDismissed = false
        lastLiveNotification = intent?.getBooleanExtra(EXTRA_LIVE_NOTIFICATION, false) ?: false
        startForeground(
            VpnNotifications.ID,
            VpnNotifications.build(
                this,
                VpnStatus(VpnPhase.CONNECTING, serverName = intent?.getStringExtra(EXTRA_SERVER).orEmpty()),
                liveUpdates = lastLiveNotification,
            ),
        )

        val config = intent?.getStringExtra(EXTRA_CONFIG).orEmpty()
        val serverName = intent?.getStringExtra(EXTRA_SERVER).orEmpty()
        geoDirectory = intent?.getStringExtra(EXTRA_GEO).orEmpty()
        val splitMode = runCatching {
            SplitMode.valueOf(intent?.getStringExtra(EXTRA_SPLIT_MODE) ?: SplitMode.OFF.name)
        }.getOrDefault(SplitMode.OFF)
        val splitPackages = intent?.getStringArrayExtra(EXTRA_SPLIT_PACKAGES)?.toSet().orEmpty()
        val liveNotification = intent?.getBooleanExtra(EXTRA_LIVE_NOTIFICATION, false) ?: false
        profileSubscriptionUrls = intent?.getStringArrayExtra(EXTRA_SUBSCRIPTION_URLS).orEmpty().toSet()
        val tunnelParams = TunnelParams(
            mtu = intent?.getIntExtra(EXTRA_MTU, 1500) ?: 1500,
            ipv6 = intent?.getBooleanExtra(EXTRA_IPV6, true) ?: true,
            dns = intent?.getStringArrayExtra(EXTRA_DNS)?.toList().orEmpty(),
            splitMode = splitMode,
            splitPackages = splitPackages,
            fakeDns = intent?.getBooleanExtra(EXTRA_FAKE_DNS, false) ?: false,
            tcpStack = intent?.getStringExtra(EXTRA_TCP_STACK) ?: "user",
            serverDns = intent?.getStringExtra(EXTRA_SERVER_DNS) ?: "auto",
            proxyOnly = intent?.getBooleanExtra(EXTRA_PROXY_ONLY, false) ?: false,
            proxyPort = intent?.getIntExtra(EXTRA_PROXY_PORT, 10808) ?: 10808,
            randomLocalPort = intent?.getBooleanExtra(EXTRA_RANDOM_LOCAL_PORT, false) ?: false,
            autoReconnect = intent?.getBooleanExtra(EXTRA_AUTO_RECONNECT, true) ?: true,
            keepalive = intent?.getBooleanExtra(EXTRA_KEEPALIVE, false) ?: false,
            background = intent?.getBooleanExtra(EXTRA_BACKGROUND, false) ?: false,
            proxyHosts = intent?.getStringArrayExtra(EXTRA_PROXY_HOSTS)?.toList().orEmpty(),
            chainConfig = intent?.getStringExtra(EXTRA_CHAIN_CONFIG),
            chainProfile = intent?.getStringExtra(EXTRA_CHAIN_PROFILE),
            bootstrapHostsJson = intent?.getStringExtra(EXTRA_BOOTSTRAP_HOSTS) ?: "{}",
        )
        connect(config, serverName, tunnelParams, liveNotification)
        return START_STICKY
    }

    private fun cancelRecovery() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private class ReloadRequest(
        val revision: Long,
        val config: String,
        val serverId: String,
        val serverName: String,
        val urls: Set<String>,
        val options: TunnelOptions?,
        val splitMode: SplitMode?,
        val splitPackages: Set<String>?,
        val bootstrap: String,
    )

    private fun requestedProfile(request: ReloadRequest): Profile {
        val previous = checkNotNull(params)
        check(request.config.isNotBlank() && AndroidTunnelConfig.profileId(request.config) == request.serverId) {
            "Invalid VPN profile"
        }
        val mode = request.splitMode ?: previous.splitMode
        val packages = request.splitPackages ?: previous.splitPackages
        val next = request.options?.let {
            tunnelParams(it, request.serverId, mode, packages, request.bootstrap)
        } ?: previous.copy(splitMode = mode, splitPackages = packages)
        return Profile(request.config, request.serverName, next.keepProxyPort(previous), request.urls)
    }

    private fun TunnelParams.keepProxyPort(previous: TunnelParams) =
        if (previous.proxyOnly && proxyOnly && previous.randomLocalPort && randomLocalPort) {
            copy(proxyPort = previous.proxyPort)
        } else this

    private fun SavedVpnProfile.toTunnelParams(): TunnelParams =
        tunnelParams(options, server.id, settings.splitMode, settings.splitPackages, bootstrapHostsJson)

    private fun tunnelParams(
        options: TunnelOptions,
        serverId: String,
        splitMode: SplitMode,
        splitPackages: Set<String>,
        bootstrapHostsJson: String,
    ): TunnelParams {
        val chain = options.chainServer?.takeIf { it.id != serverId }
        val chainConfig = chain?.let { runCatching { it.coreInput() }.getOrNull() }?.let {
            if (it is JsonPrimitive) it.content else it.toString()
        }
        return TunnelParams(
            mtu = options.mtu,
            ipv6 = options.ipv6,
            dns = options.dnsServers,
            splitMode = splitMode,
            splitPackages = splitPackages,
            fakeDns = options.fakeDns,
            tcpStack = options.tcpStack.wire,
            serverDns = options.serverDns,
            proxyOnly = options.proxyOnly,
            proxyPort = options.proxyPort,
            randomLocalPort = options.randomLocalPort,
            autoReconnect = options.autoReconnect,
            keepalive = options.keepalive,
            background = options.balancerBackgroundProbes,
            proxyHosts = options.proxyHosts,
            chainConfig = chainConfig,
            chainProfile = chain?.id,
            bootstrapHostsJson = bootstrapHostsJson,
        )
    }

    private fun switchFavorite(id: String, current: VpnStatus) {
        if (profileJob?.isActive == true) return
        val store = AndroidServerStore(applicationContext)
        val before = store.loadSelectedId()
        profileJob = serviceScope.launch {
            try {
                val profile = withContext(Dispatchers.IO) { loadSavedVpnProfile(applicationContext, id) }
                // A manual change, pause or stop takes priority while building the new profile.
                if (status.value !== current || store.loadSelectedId() != before) return@launch
                check(AndroidTunnelConfig.profileId(profile.config) == id)
                val nextParams = profile.toTunnelParams().keepProxyPort(checkNotNull(params))
                reload(Profile(profile.config, profile.server.name, nextParams,
                    profile.options.subscriptionUrlsFor(profile.server)))
                if (!revoked) store.saveSelectedId(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                android.widget.Toast.makeText(applicationContext, R.string.vpn_widget_switch_error, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun connectSavedProfile() {
        notificationDismissed = false
        val connecting = VpnStatus(VpnPhase.CONNECTING)
        startForeground(VpnNotifications.ID, VpnNotifications.build(this, connecting, liveUpdates = false))
        publish(connecting)
        profileJob = serviceScope.launch {
            try {
                val profile = withContext(Dispatchers.IO) { loadSavedVpnProfile(applicationContext) }
                if (!profile.options.proxyOnly) {
                    check(VpnService.prepare(this@VeilVpnService) == null) { getString(R.string.vpn_controls_permission) }
                }
                geoDirectory = profile.geoDirectory
                lastLiveNotification = profile.settings.liveNotification
                profileSubscriptionUrls = profile.options.subscriptionUrlsFor(profile.server)
                connect(
                    profile.config,
                    profile.server.name,
                    profile.toTunnelParams(),
                    profile.settings.liveNotification,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(error.message ?: getString(R.string.vpn_controls_error))
            }
        }
    }

    private fun connect(
        configJson: String,
        serverName: String,
        tunnelParams: TunnelParams,
        liveNotification: Boolean,
    ) {
        publish(VpnStatus(VpnPhase.CONNECTING, serverName = serverName))
        notifyState()

        if (configJson.isBlank()) {
            fail("Пустой конфиг")
            return
        }
        if (!dev.yzewe.rynet.core.Native.available) {
            fail("Не удалось загрузить veil-core")
            return
        }

        cancelRecovery()
        val token = operations.advance()
        profileJob?.cancel()
        profileJob = serviceScope.launch {
            try {
                val resolvedParams = withContext(Dispatchers.IO) {
                    operations.run(token) {
                        session.reset()
                        val resolved = tunnelParams.withResolvedPort()
                        restart(token, resolved, configJson, reconnecting = false)
                        resolved
                    }
                } ?: return@launch
                if (!operations.current(token) || revoked) return@launch
                activeServerName = serverName
                lastConfig = configJson
                lastLiveNotification = liveNotification
                paused = false
                publish(
                    VpnStatus(
                        phase = VpnPhase.CONNECTED,
                        serverName = serverName,
                        coreVersion = VeilCore.version,
                        connectedSince = session.since,
                        proxyEndpoint = resolvedParams.proxyEndpoint,
                    ),
                )
                notifyState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Throwable) {
                if (operations.current(token) && !revoked) {
                    fail(tr("Не удалось запустить VPN", "Could not start VPN"))
                }
            }
        }
    }

    private class Profile(
        val config: String,
        val name: String,
        val settings: TunnelParams,
        val urls: Set<String>,
    )

    /** All native mutations, from releasing the handle to starting its replacement,
     * run under the same lock as stop and revoke. Never reuse a partially started B. */
    private fun restart(token: Long, settings: TunnelParams, config: String, reconnecting: Boolean = true) {
        if (reconnecting || tun != null || VeilCore.isRunning) stopCore(reconnecting)
        runCatching { tun?.close() }
        tun = null
        check(!revoked && operations.current(token))
        if (!settings.proxyOnly) tun = checkNotNull(openTun(settings)) { "TUN unavailable" }
        check(!revoked && operations.current(token))
        startCore(config, settings).onFailure {
            // start() can allocate a handle before an exception. Release it
            // even if the next retry is several seconds away.
            runCatching { stopCore(reconnecting = true) }
            runCatching { tun?.close() }
            tun = null
        }.getOrThrow()
        if (!revoked && operations.current(token)) params = settings
    }

    private fun accept(profile: Profile) {
        activeServerName = profile.name
        lastConfig = profile.config
        profileSubscriptionUrls = profile.urls
    }

    private suspend fun reload(requested: Profile) {
        check(!revoked && requested.config.isNotBlank() && lastConfig.isNotBlank())
        val previous = Profile(lastConfig, activeServerName, checkNotNull(params), profileSubscriptionUrls)
        cancelRecovery()
        val token = operations.advance()
        if (paused) {
            // A paused switch only stages the choice. Never start the engine while paused.
            session.reloadedWhilePaused(AndroidTunnelConfig.profileId(requested.config))
            params = requested.settings
            accept(requested)
            publish(VpnStatus(VpnPhase.PAUSED, serverName = activeServerName, connectedSince = session.since))
            notifyState()
            return
        }

        val canReload = !status.value.reconnecting && !previous.settings.requiresTunRestart(requested.settings)
        publish(VpnStatus(VpnPhase.CONNECTING, serverName = requested.name))
        notifyState()
        val outcome = withContext(Dispatchers.IO) {
            operations.run(token) {
                operations.replace(token, previous, requested, hotReload = { next ->
                    canReload && (previous.settings.proxyOnly || tun != null) && VeilCore.isRunning &&
                        reconfigureCore(next.config, next.settings).isSuccess.also { ok ->
                            if (ok) params = next.settings
                        }
                }, restart = { profile ->
                    runCatching {
                        // A rollback must restore the exact resolved port that was in use.
                        val settings = if (profile === previous) profile.settings else profile.settings.withResolvedPort()
                        restart(token, settings, profile.config)
                    }.isSuccess
                })
            }
        } ?: error("VPN session changed")
        check(operations.current(token) && !revoked)
        when (outcome) {
            SwitchResult.APPLIED -> accept(requested)
            SwitchResult.RESTORED -> accept(previous)
            SwitchResult.SUPERSEDED -> error("VPN session changed")
            SwitchResult.FAILED -> {
                val message = tr("Не удалось применить настройки и восстановить VPN", "VPN change and recovery both failed")
                fail(message)
                error(message)
            }
        }
        publish(VpnStatus(
            phase = VpnPhase.CONNECTED,
            serverName = activeServerName,
            coreVersion = VeilCore.version,
            connectedSince = session.since,
            proxyEndpoint = params?.proxyEndpoint,
        ))
        notifyState()
        check(outcome == SwitchResult.APPLIED) {
            tr("Не удалось применить изменения. Возвращены прежние настройки VPN.",
                "Change failed. The previous VPN configuration was restored.")
        }
    }

    private fun pause() {
        if (paused) return
        paused = true
        stopCore()
        runCatching { tun?.close() }
        tun = null
        publish(VpnStatus(VpnPhase.PAUSED, serverName = activeServerName, connectedSince = session.since))
        notifyState()
    }

    private fun resume() {
        if (!paused) return
        val tunnelParams = params
        if (tunnelParams == null || lastConfig.isBlank()) {
            teardown(resetStatus = true)
            stopSelf()
            return
        }
        publish(VpnStatus(VpnPhase.CONNECTING, serverName = activeServerName))
        notifyState()
        if (!tunnelParams.proxyOnly) {
            val fresh = runCatching { openTun(tunnelParams) }.getOrNull()
            if (fresh == null) {
                paused = false
                fail("Не удалось вернуть VPN: проверьте разрешение на VPN")
                return
            }
            tun = fresh
        }
        startCore(lastConfig, tunnelParams).onFailure {
            paused = false
            fail(tr("Не удалось возобновить VPN", "Could not resume VPN"))
            return
        }
        paused = false
        publish(
            VpnStatus(
                phase = VpnPhase.CONNECTED,
                serverName = activeServerName,
                coreVersion = VeilCore.version,
                connectedSince = session.since,
                proxyEndpoint = tunnelParams.proxyEndpoint,
            ),
        )
        notifyState()
    }

    private fun teardown(resetStatus: Boolean) {
        val token = operations.advance()
        cancelRecovery()
        profileJob?.cancel()
        profileJob = null
        operations.run(token) {
            profileSubscriptionUrls = emptySet()
            session.reset()
            runCatching { stopCore() }
            runCatching { tun?.close() }
            tun = null
            params = null
            activeServerName = ""
            lastConfig = ""
            geoDirectory = ""
            paused = false
        }
        if (resetStatus) {
            reset(this)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
                else @Suppress("DEPRECATION") stopForeground(true)
            }
        }
    }

    private fun fail(message: String) {
        teardown(resetStatus = false)
        publish(VpnStatus(VpnPhase.ERROR, message))
        notifyState()
        stopSelf()
    }

    override fun onRevoke() {
        // This callback can arrive on a Binder thread in the middle of JNI work.
        revoked = true
        operations.advance()
        serviceScope.launch { teardown(resetStatus = true) }
        super.onRevoke()
    }

    override fun onDestroy() {
        revoked = true
        teardown(resetStatus = status.value.phase != VpnPhase.ERROR)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun notifyState() {
        if (notificationDismissed) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // A dismissed or unavailable notification cannot reject an applied profile.
        runCatching { manager.notify(VpnNotifications.ID, VpnNotifications.build(this, status.value, lastLiveNotification)) }
    }
}

internal fun TunnelOptions.subscriptionUrlsFor(server: ProxyConfig): Set<String> = buildSet {
    server.source?.let(::add)
    groups.firstOrNull { it.id == server.id }?.source?.let(::add)
    balancerMembers.mapNotNullTo(this) { it.source }
}
