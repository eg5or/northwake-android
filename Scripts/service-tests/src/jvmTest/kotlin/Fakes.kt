package dev.local.veil.platform

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import dev.local.veil.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

internal object Fakes {
    lateinit var service: VeilVpnService
    val notifications = CopyOnWriteArrayList<VpnStatus>()
    val errors = CopyOnWriteArrayList<String>()
    val events = CopyOnWriteArrayList<String>()
    val fds = ConcurrentHashMap<Int, String>()
    val seq = AtomicInteger(50)
    val failStarts = ConcurrentHashMap.newKeySet<String>()
    val failHot = ConcurrentHashMap.newKeySet<String>()
    val allowedPackages = CopyOnWriteArrayList<String>()
    var liveNotification = false
    @Volatile var interceptStart: ((Intent, Boolean) -> Unit)? = null
    var stopCalls = 0
    var foreground = false
    var selected = "A"
    var clockAdvance = 0L
    var forbidForeground = false
    @Volatile var onSavedRead: (() -> Unit)? = null
    var held: Intent? = null
    var lastReload: Intent? = null
    var retainReload = false
    @Volatile var postStart: (() -> Unit)? = null
    @Volatile var onStart: ((String) -> Unit)? = null
    @Volatile var refuseMTU: Int? = null
    fun openTun(mtu: Int, dns: List<String>): ParcelFileDescriptor? {
        check(mtu > 0)
        if (refuseMTU == mtu) {
            events += "refused:$mtu"
            return null
        }
        val fd = seq.incrementAndGet()
        if (fds.isNotEmpty()) errors += "previous fd left open"
        fds[fd] = "$mtu/$dns"
        events += "open:$mtu"
        return ParcelFileDescriptor(fd)
    }
    fun closeTun(fd: Int) {
        if (fds.remove(fd) == null) errors += "double close"
        if (VeilCore.isRunning) errors += "closed under running handle"
        events += "close"
    }
    // Validate outbound Intents only. Tests can deliver a malformed Intent
    // directly to the real service without filtering it in the Android stub.
    fun send(intent: Intent, foreground: Boolean) {
        if (intent.action == VeilVpnService.ACTION_START) {
            val id = intent.getStringExtra("start_id")
            check(intent.snapshot().keys == setOf("start_id") && id != null &&
                runCatching { UUID.fromString(id).toString().equals(id, ignoreCase = true) }.getOrDefault(false)
            ) { "Unexpected ACTION_START extras or invalid UUID" }
            interceptStart?.let { it(intent, foreground); return }
        }
        dispatch(intent)
    }

    fun dispatch(intent: Intent) {
        if (intent.action == VeilVpnService.ACTION_RELOAD) {
            val contents = intent.snapshot()
            if (contents.keys != setOf("reload_id") ||
                runCatching { java.util.UUID.fromString(contents.getValue("reload_id") as String) }.isFailure) {
                errors += "unexpected reload Intent payload"
            }
            lastReload = intent
        }
        if (retainReload && intent.action == VeilVpnService.ACTION_RELOAD) {
            held = intent
            return
        }
        val target = service
        Dispatchers.Main.dispatch(EmptyCoroutineContext, Runnable {
            try { target.onStartCommand(intent, 0, seq.incrementAndGet()) }
            catch (e: Throwable) { errors += "handler: $e"; e.printStackTrace() }
        })
    }
    fun reset() {
        check(!VeilCore.isRunning && fds.isEmpty() && errors.isEmpty()) { "$errors $events" }
        foreground = false; stopCalls = 0; selected = "A"
        notifications.clear(); events.clear(); failStarts.clear(); failHot.clear()
        allowedPackages.clear(); liveNotification = false; interceptStart = null
        held = null; lastReload = null; retainReload = false; onStart = null; postStart = null; refuseMTU = null
        clockAdvance = 0L
        forbidForeground = false
        onSavedRead = null
        service = VeilVpnService()
        VeilVpnService.reset(service)
    }
}
internal object VeilCore {
    const val version = "fake"
    @Volatile var active: String? = null
    @Volatile var launchOptions: CoreLaunchOptions? = null
    @Volatile var launchConfig: String? = null
    val isRunning: Boolean get() = active != null
    @Volatile var tid = 0
    @Synchronized fun isCurrentThread(t: Int) = tid == t && isRunning
    @Synchronized fun start(service: VeilVpnService, tunFd: Int, config: String, launch: CoreLaunchOptions): String {
        val id = AndroidTunnelConfig.profileId(config)
        if (active != null) {
            Fakes.errors += "disposed handle required"
            error("engine already running")
        }
        if (!launch.proxyOnly && tunFd !in Fakes.fds.keys) Fakes.errors += "invalid descriptor"
        active = id
        tid++
        launchConfig = config
        launchOptions = launch
        Fakes.events += "start:$id"
        Fakes.onStart?.invoke(id)
        // Simulate an error after allocating a native handle but before start returns.
        if (id in Fakes.failStarts) error("synthetic private failure")
        return id
    }
    @Synchronized fun reconfigure(service: VeilVpnService, config: String, launch: CoreLaunchOptions): String {
        check(isRunning)
        val id = AndroidTunnelConfig.profileId(config)
        Fakes.events += "hot:$id"
        if (id in Fakes.failHot) error("synthetic unsupported change")
        active = id
        launchOptions = launch
        return id
    }
    @Synchronized fun stop(reconnecting: Boolean = false) {
        Fakes.events += "stop:$active"
        active = null
        launchOptions = null
        launchConfig = null
    }
}
object AndroidTunnelConfig {
    fun profileId(config: String) = Json.parseToJsonElement(config).jsonObject.getValue("remarks").jsonPrimitive.content
}
object VpnNotifications {
    const val ID = 1
    fun build(context: Context, status: VpnStatus, liveUpdates: Boolean): Any {
        Fakes.liveNotification = liveUpdates
        Fakes.notifications += status
        return status
    }
}
class AndroidServerStore(context: Context) {
    fun loadSelectedId() = Fakes.selected
    fun saveSelectedId(id: String) { Fakes.selected = id }
}
data class FakeSettings(val splitMode: SplitMode = SplitMode.OFF, val splitPackages: Set<String> = emptySet(), val liveNotification: Boolean = false)
data class SavedVpnProfile(
    val server: ProxyConfig,
    val options: TunnelOptions,
    val settings: FakeSettings = FakeSettings(),
    val config: String,
    val geoDirectory: String = "fixture",
    val bootstrapHostsJson: String = "{}"
)
internal fun payload(id: String) = """{"remarks":"$id"}"""
internal fun options(mtu: Int = 1430): TunnelOptions {
    val dns = if (mtu == 1430) "192.0.2.11" else "192.0.2.12"
    return TunnelOptions(mtu = mtu, dnsServers = listOf(dns), randomLocalPort = false, autoReconnect = true)
}
suspend fun loadSavedVpnProfile(context: Context, favoriteId: String? = null): SavedVpnProfile {
    val id = favoriteId ?: Fakes.selected
    Fakes.onSavedRead?.invoke()
    return SavedVpnProfile(ProxyConfig(id), options(), config = payload(id))
}
