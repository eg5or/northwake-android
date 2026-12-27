package dev.local.veil.sharing
object AndroidInternetSharing {
    fun get(context: Any) = this
    fun onCoreReady() { dev.local.veil.platform.Fakes.postStart?.invoke() }
    fun onCoreStopping(reconnecting: Boolean) = Unit
}
