package dev.local.veil.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Activity results carry no request ID. Keep the dialog's slot until its result
 * arrives, even if the connection that opened it was cancelled in the meantime.
 * Both methods run on the activity's main dispatcher.
 */
internal class VpnPermissionRequest {
    private var dialog: CompletableDeferred<Boolean>? = null

    suspend fun ask(launch: () -> Unit): Boolean {
        currentCoroutineContext().ensureActive()
        if (dialog != null) return false
        val reply = CompletableDeferred<Boolean>()
        dialog = reply
        try {
            launch()
        } catch (failure: Throwable) {
            if (dialog === reply) dialog = null
            throw failure
        }
        return reply.await()
    }

    fun respond(granted: Boolean) {
        val reply = dialog ?: return
        dialog = null
        reply.complete(granted)
    }
}
