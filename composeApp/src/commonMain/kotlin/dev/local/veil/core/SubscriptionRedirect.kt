package dev.local.veil.core

import dev.local.veil.platform.subscriptionOrigin

internal class SubscriptionTooLarge : IllegalStateException("Subscription exceeds 16 MiB")

/** The message must be safe even if a platform logs the exception. */
class RedirectFailure(val reason: Reason) : IllegalStateException(reason.name) {
    enum class Reason { DENIED, UNSAFE, TOO_MANY }
}

/**
 * One transaction per subscription request. The transport must ask again
 * before each off-origin hop, including after a fallback request. The UI
 * commits staged decisions only together with an accepted node list.
 */
internal class SubscriptionRedirect(
    source: String,
    approved: List<String>,
    private val automatic: Boolean,
) {
    private val origin = subscriptionOrigin(source)
    private val trusted = approved.filterTo(linkedSetOf(), ::valid)
    var needsReview = false
        private set

    private fun valid(destination: String): Boolean =
        destination.startsWith("https://") &&
            destination != origin && subscriptionOrigin(destination) == destination

    fun decisions(): List<String> = trusted.toList()

    suspend fun allow(
        from: String,
        to: String,
        current: () -> Boolean,
        ask: suspend (String, String) -> Boolean,
    ): Boolean {
        if (from != origin || !valid(to) || !current()) return false
        if (to in trusted) return true
        if (automatic || !ask(from, to)) {
            needsReview = true
            return false
        }
        if (!current()) return false
        trusted.add(to)
        return true
    }
}

// Provider titles and skipped-entry names may themselves contain a link.
internal fun sourceLabel(label: String, fallback: String): String =
    label.trim().takeIf { value ->
        value.isNotEmpty() && value.none { it in "/\\?" || it.isISOControl() } &&
            ('#' !in value || value.substringBefore('#').endsWith(' ')) &&
            !value.contains("%2f", ignoreCase = true)
    } ?: fallback
