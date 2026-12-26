package dev.local.veil.core

/**
 * Northwake's event-driven link recovery. No timers, polling, endpoint probes
 * or persisted network identifiers. Callers serialize all events per session.
 */
internal class LinkRefresh<N : Any, P : Any>(initialNetwork: N?, initialPath: P?) {
    private var current = initialNetwork
    private var path = initialPath
    private var awaitingValidation = false

    fun available(network: N) {
        if (network != current) {
            current = network
            path = null
            awaitingValidation = false
        }
    }

    fun lost(network: N) {
        if (current != network) return
        current = null
        path = null
        awaitingValidation = false
    }

    /** Android may restore connectivity after a captive portal without changing the route. */
    fun validation(network: N, valid: Boolean): Boolean {
        if (current != network) return false
        val refresh = valid && awaitingValidation && path != null
        awaitingValidation = !valid
        return refresh
    }

    /** Ignore late callbacks for the previous network during a handoff. */
    fun changed(network: N, next: P): Boolean {
        if (current != network || next == path) return false
        path = next
        return true
    }
}
