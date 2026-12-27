package dev.local.veil.platform

import dev.local.veil.core.TunnelOptions
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private val status: VpnStatus get() = VeilVpnService.status.value
private val host get() = Fakes.service
private fun assertThat(value: Boolean, label: String) {
    check(value) { "$label: phase=$status active=" + VeilCore.active + " events=" + Fakes.events + " errors=" + Fakes.errors }
}
private suspend fun waitUntil(predicate: () -> Boolean) {
    withTimeout(10_000) { while (!predicate()) delay(3) }
}
private fun verifyLive(id: String, mtu: Int = 1430) {
    val dns = options(mtu).dnsServers
    assertThat(status.isConnected && status.serverName == id && VeilCore.active == id, "selected server $id")
    assertThat(status.profileSubscriptionUrls == setOf("source-$id"), "profile subscription set")
    assertThat(status.connectedSince > 0 && !status.reconnecting, "running session")
    assertThat(Fakes.fds.size == 1 && Fakes.fds.values.single() == "$mtu/$dns", "exact descriptor settings")
    assertThat(VeilCore.launchOptions?.mtu == mtu, "engine MTU")
    assertThat(Fakes.foreground && Fakes.errors.isEmpty(), "foreground or stub invariants")
}
private suspend fun open() {
    Fakes.reset()
    VeilVpnService.start(
        context = host,
        configJson = payload("A"),
        serverId = "A",
        serverName = "A",
        subscriptionUrls = setOf("source-A"),
        options = options(),
        geoDirectory = "fixture",
    )
    waitUntil { status.isConnected || status.phase == VpnPhase.ERROR }
    verifyLive("A")
}
private suspend fun reload(
    id: String = "B", candidate: TunnelOptions = options(),
    config: String = payload(id), rev: Long = VeilVpnService.revision,
) {
    withTimeout(10_000) {
        VeilVpnService.reload(
            context = host,
            configJson = config,
            serverId = id,
            serverName = id,
            subscriptionUrls = setOf("source-$id"),
            options = candidate,
            expectedRevision = rev,
        )
    }
}
private suspend fun expectRejected(block: suspend () -> Unit) {
    val error = runCatching { block() }.exceptionOrNull()
    assertThat(error != null && error !is CancellationException, "request rejected with definitive failure")
    assertThat("synthetic private" !in error.toString(), "service error must not echo JNI details")
}
private fun verifyStopped() {
    assertThat(status.phase == VpnPhase.DISCONNECTED, "disconnected")
    assertThat(!VeilCore.isRunning && Fakes.fds.isEmpty(), "no native handles or descriptors")
    assertThat(!Fakes.foreground && Fakes.errors.isEmpty(), "foreground removed")
    assertThat(status.profileSubscriptionUrls.isEmpty() && status.connectedSince == 0L, "session metadata cleared")
}
private suspend fun close() {
    VeilVpnService.stop(host)
    waitUntil { status.phase == VpnPhase.DISCONNECTED }
    verifyStopped()
    host.onDestroy()
}
private suspend fun scenario(name: String, block: suspend () -> Unit) {
    open()
    block()
    close()
    println("PASS $name")
}

private suspend fun checks() {
    scenario("START A -> accepted hot RELOAD B -> STOP") {
        val oldFd = Fakes.fds.keys.single()
        reload()
        verifyLive("B")
        assertThat(Fakes.fds.keys.single() == oldFd && "hot:B" in Fakes.events, "hot preserves TUN")
    }
    scenario("ACTION_RELOAD only contains opaque ID, duplicate delivery ignored") {
        val chain = dev.local.veil.core.ProxyConfig("synthetic-chain")
        val opts = options().copy(chainServer = chain)
        val large = "{\"remarks\":\"B\",\"padding\":\"" + "Z".repeat(1_200_000) + "\"}"
        reload(candidate = opts, config = large)
        verifyLive("B")
        assertThat(VeilCore.launchOptions?.chainProfile == chain.id, "in-memory options lost")
        val dispatch = checkNotNull(Fakes.lastReload)
        assertThat(dispatch.snapshot().keys == setOf("reload_id"), "unexpected Intent extras")
        val n = Fakes.events.size
        Fakes.dispatch(dispatch)
        delay(30)
        verifyLive("B")
        assertThat(n == Fakes.events.size, "request replay should be ignored")
    }
    scenario("failed hot reload -> full B succeeds -> STOP") {
        Fakes.failHot += "B"
        reload()
        verifyLive("B")
        assertThat("hot:B" in Fakes.events && "start:B" in Fakes.events, "restart after hot failure")
    }
    scenario("partial B handle -> restore exact A settings and timer -> STOP") {
        val since = status.connectedSince
        val initialLaunch = VeilCore.launchOptions
        Fakes.failStarts += "B"
        delay(10)
        expectRejected { reload(candidate = options(1390).copy(ipv6 = false, keepalive = true)) }
        verifyLive("A")
        assertThat(status.connectedSince == since && VeilCore.launchOptions == initialLaunch, "rollback retains A")
        assertThat(Fakes.events.filter { it.startsWith("start:") } == listOf("start:A", "start:B", "start:A"), "rollback exactly once")
        assertThat(Fakes.events.contains("stop:B"), "partial handle disposed")
    }
    scenario("TUN creation denied for B -> restore A -> STOP") {
        Fakes.refuseMTU = 1390
        expectRejected { reload(candidate = options(1390)) }
        verifyLive("A")
        assertThat("refused:1390" in Fakes.events && "start:B" !in Fakes.events, "rejected before B start")
    }
    scenario("B and rollback A both fail -> ERROR with no TUN -> STOP") {
        Fakes.failHot += "B"
        Fakes.failStarts += setOf("A", "B")
        exceptBoth()
    }
    scenario("PAUSE -> stage B only -> resume B -> STOP") {
        VeilVpnService.togglePause(host)
        waitUntil { status.isPaused }
        val events = Fakes.events.size
        reload(candidate = options(1390))
        assertThat(status.isPaused && status.serverName == "B" && status.connectedSince == 0L, "staged selection")
        assertThat(!VeilCore.isRunning && Fakes.fds.isEmpty() && Fakes.events.size == events, "pause stays offline")
        VeilVpnService.togglePause(host)
        waitUntil { status.isConnected }
        verifyLive("B", 1390)
    }
    scenario("mismatched profile ID cannot replace A") {
        val events = Fakes.events.size
        expectRejected { reload(config = payload("C")) }
        verifyLive("A")
        assertThat(events == Fakes.events.size, "invalid config touched native core")
    }
    scenario("favorite B failed -> A stays selected, next favorite C succeeds") {
        Fakes.failHot += "B"
        Fakes.failStarts += "B"
        VeilVpnService.switchFavorite(host, "B")
        waitUntil { Fakes.events.count { it == "start:A" } == 2 && status.isConnected }
        verifyLive("A")
        assertThat(Fakes.selected == "A", "failed favorite was persisted")
        VeilVpnService.switchFavorite(host, "C")
        waitUntil { Fakes.selected == "C" && status.isConnected }
        verifyLive("C")
    }
    scenario("stale revision and rejected old engine callback leave B active") {
        val oldRev = VeilVpnService.revision
        val oldTid = VeilCore.tid
        reload(candidate = options(1390))
        expectRejected { reload(id = "C", rev = oldRev) }
        host.onCoreExit(oldTid, "old engine")
        delay(30)
        verifyLive("B", 1390)
    }
    scenario("cancelled caller cannot dispatch a late reload") {
        coroutineScope {
            Fakes.retainReload = true
            val change = async { reload() }
            waitUntil { Fakes.held != null }
            change.cancelAndJoin()
            Fakes.retainReload = false
            Fakes.dispatch(checkNotNull(Fakes.held))
            delay(20)
            verifyLive("A")
            assertThat("hot:B" !in Fakes.events, "cancelled reload reached core")
        }
    }
    scenario("manual reload B supersedes a queued reconnect A") {
        host.onCoreExit(VeilCore.tid, "fixture exit")
        waitUntil { status.reconnecting }
        reload()
        verifyLive("B")
        delay(2_100)
        verifyLive("B")
        assertThat(Fakes.events.count { it == "start:A" } == 1, "late reconnect A")
    }
    open()
    coroutineScope {
        Fakes.retainReload = true
        val queued = async { expectRejected { reload() } }
        waitUntil { Fakes.held != null }
        VeilVpnService.stop(host)
        waitUntil { status.phase == VpnPhase.DISCONNECTED }
        Fakes.retainReload = false
        Fakes.dispatch(checkNotNull(Fakes.held))
        queued.await()
        VeilVpnService.togglePause(host)
        delay(20)
        verifyStopped()
        host.onDestroy()
    }
    println("PASS STOP before queued reload and stale PAUSE -> remains disconnected")

    open()
    val entered = CountDownLatch(1)
    val resume = CountDownLatch(1)
    val oldRevision = VeilVpnService.revision
    Fakes.onStart = { id ->
        if (id == "A") {
            entered.countDown()
            if (!resume.await(4, TimeUnit.SECONDS)) Fakes.errors += "forced release"
        }
    }
    host.onCoreExit(VeilCore.tid, "fixture exit")
    waitUntil { entered.count == 0L }
    coroutineScope {
        val release = launch(Dispatchers.Default) {
            waitUntil { VeilVpnService.revision != oldRevision }
            resume.countDown()
        }
        VeilVpnService.stop(host)
        release.join()
        waitUntil { status.phase == VpnPhase.DISCONNECTED }
    }
    delay(25)
    verifyStopped()
    assertThat(Fakes.notifications.count { it.isConnected } == 1, "late CONNECTED published")
    host.onDestroy()
    println("PASS STOP while reconnect is inside JNI -> no late handle or CONNECTED")
    delayedReconnectStop()
    cancelInsideStart("STOP")
    cancelInsideStart("revoke")
    cancelInsideStart("START C")
    reconnectDuringB()
    prematureExit()
    earlyReconnectExit()
    postReturnExit()
}

private suspend fun earlyReconnectExit() {
    open()
    val delivered = CountDownLatch(1)
    Fakes.onStart = { id ->
        if (id == "A" && delivered.count > 0) {
            host.onCoreExit(VeilCore.tid, "early reconnect exit")
            delivered.countDown()
            Thread.sleep(35)
        }
    }
    host.onCoreExit(VeilCore.tid, "first exit")
    waitUntil { delivered.count == 0L }
    waitUntil { status.reconnecting && status.reconnectAttempt == 2 }
    assertThat(Fakes.notifications.count { it.isConnected } == 1, "failed reconnect cannot report CONNECTED")
    waitUntil { status.isConnected && Fakes.events.count { it == "start:A" } == 3 }
    verifyLive("A")
    close()
    println("PASS immediate exit of reconnect attempt A triggers attempt 2 then recovery")
}

private suspend fun postReturnExit() {
    open()
    val delivered = CountDownLatch(1)
    Fakes.postStart = {
        if (delivered.count > 0) {
            host.onCoreExit(VeilCore.tid, "fixture-secret")
            delivered.countDown()
            Thread.sleep(35)
        }
    }
    host.onCoreExit(VeilCore.tid, "initial-secret")
    waitUntil { delivered.count == 0L }
    waitUntil { Fakes.events.count { it == "start:A" } == 3 && status.isConnected }
    verifyLive("A")
    assertThat(Fakes.notifications.none { it.message?.contains("secret") == true }, "raw JNI error in status")
    close()
    println("PASS exit after native start but before Main commit triggers another reconnect with generic error")
}

private suspend fun delayedReconnectStop() {
    open()
    host.onCoreExit(VeilCore.tid, "fixture exit")
    waitUntil { status.reconnecting }
    VeilVpnService.stop(host)
    waitUntil { status.phase == VpnPhase.DISCONNECTED }
    delay(2100)
    verifyStopped()
    assertThat(Fakes.events.count { it == "start:A" } == 1, "late reconnect A after STOP")
    host.onDestroy()
    println("PASS STOP before reconnect A delay expires -> remains disconnected")
}

private class BlockNativeStart(id: String) {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    init {
        Fakes.onStart = { next ->
            if (next == id) {
                entered.countDown()
                if (!release.await(4, TimeUnit.SECONDS)) Fakes.errors += "forced release for $next"
            }
        }
    }
    suspend fun untilBlocked() = waitUntil { entered.count == 0L }
    fun releaseAfterRevision(scope: CoroutineScope): Job {
        val token = VeilVpnService.revision
        return scope.launch(Dispatchers.Default) {
            waitUntil { VeilVpnService.revision != token }
            release.countDown()
        }
    }
}

private suspend fun cancelInsideStart(action: String) = coroutineScope {
    open()
    val gate = BlockNativeStart("B")
    val result = async { runCatching { reload(candidate = options(1390)) } }
    gate.untilBlocked()
    val worker = gate.releaseAfterRevision(this)
    when (action) {
        "STOP" -> VeilVpnService.stop(host)
        "revoke" -> launch(Dispatchers.IO) { host.onRevoke() }
        "START C" -> VeilVpnService.start(
            host, payload("C"), "C", "C", setOf("source-C"), options(), "fixture"
        )
    }
    worker.join()
    val failure = result.await().exceptionOrNull()
    assertThat(failure != null && failure !is TimeoutCancellationException, "cancelled B ticket must complete")
    assertThat(Fakes.notifications.none { it.isConnected && it.serverName == "B" }, "stale B appeared")
    if (action == "START C") {
        waitUntil { status.isConnected && status.serverName == "C" }
        verifyLive("C")
        close()
    } else {
        waitUntil { status.phase == VpnPhase.DISCONNECTED }
        delay(30)
        verifyStopped()
        host.onDestroy()
    }
    println("PASS $action while RELOAD B is blocked in native start -> B rejected and released")
}

private suspend fun reconnectDuringB() = coroutineScope {
    open()
    val gate = BlockNativeStart("A")
    host.onCoreExit(VeilCore.tid, "fixture exit")
    gate.untilBlocked()
    val worker = gate.releaseAfterRevision(this)
    reload(candidate = options(1390))
    worker.join()
    verifyLive("B", 1390)
    close()
    println("PASS RELOAD B while old reconnect A is inside native start")
}

private suspend fun prematureExit() {
    open()
    Fakes.onStart = { id ->
        if (id == "B") {
            host.onCoreExit(VeilCore.tid, "early B exit")
            Thread.sleep(25)
        }
    }
    val result = runCatching { reload(candidate = options(1390)) }
    Fakes.onStart = null
    delay(150)
    assertThat(result.isFailure && result.exceptionOrNull() !is TimeoutCancellationException,
        "an immediate exit during B must reject the reload")
    verifyLive("A")
    assertThat(Fakes.events.filter { it.startsWith("start:") } == listOf("start:A", "start:B", "start:A"),
        "expected the previous profile to be restored")
    assertThat(Fakes.notifications.none { it.isConnected && it.serverName == "B" }, "exited B reported as connected")
    close()
    println("PASS early B exit before start returns rejects B and rolls back to A")
}
private suspend fun exceptBoth() {
    expectRejected { reload() }
    assertThat(status.phase == VpnPhase.ERROR && status.profileSubscriptionUrls.isEmpty(), "error after dual failure")
    assertThat(Fakes.stopCalls > 0 && !VeilCore.isRunning && Fakes.fds.isEmpty(), "failed attempt cleaned up")
    assertThat(Fakes.events.count { it == "start:A" } == 2, "one rollback")
}

class ServiceScenariosTest {
    @kotlin.test.Test
    fun switchesRecoveryAndStop() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        val uncaught = AtomicReference<Throwable?>()
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, error ->
                uncaught.compareAndSet(null, error)
            }
            runBlocking { withContext(Dispatchers.Main) { withTimeout(90_000) { checks() } } }
            uncaught.get()?.let { throw it }
            check(Fakes.errors.isEmpty()) { Fakes.errors.toString() }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }
}
