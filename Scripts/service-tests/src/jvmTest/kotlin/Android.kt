package android.net

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import dev.local.veil.platform.Fakes

open class VpnService : Context() {
    companion object {
        const val START_STICKY = 1
        const val START_NOT_STICKY = 2
        const val STOP_FOREGROUND_REMOVE = 1
        fun prepare(context: Context): Intent? = null
    }
    open fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = error("No service")
    open fun onRevoke() {}
    open fun onDestroy() {}
    fun startForeground(id: Int, notification: Any) {
        check(!Fakes.forbidForeground) { "synthetic private foreground failure" }
        Fakes.foreground = true
    }
    fun stopForeground(remove: Int) { Fakes.foreground = false }
    fun stopForeground(remove: Boolean) { Fakes.foreground = false }
    fun stopSelf() { Fakes.stopCalls++ }
    fun stopSelf(startId: Int) { Fakes.stopCalls++ }
    inner class Builder {
        private var mtu = 0
        private val dns = mutableListOf<String>()
        fun setSession(value: String) = this
        fun setMtu(value: Int) = apply { mtu = value }
        fun addAddress(ip: String, bits: Int) = this
        fun addRoute(ip: String, bits: Int) = this
        fun addDnsServer(ip: String) = apply { dns += ip }
        fun addDisallowedApplication(pkg: String) = this
        fun addAllowedApplication(pkg: String) = apply { Fakes.allowedPackages += pkg }
        fun establish(): ParcelFileDescriptor? = Fakes.openTun(mtu, dns)
    }
}
class ConnectivityManager {
    fun getConnectionOwnerUid(protocol: Int, source: Any, destination: Any): Int = error("No network")
}
