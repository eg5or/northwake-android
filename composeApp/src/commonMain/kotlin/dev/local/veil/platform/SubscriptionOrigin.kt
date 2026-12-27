package dev.local.veil.platform

/** Canonical HTTP(S) scheme, ASCII host and port. Never includes credentials. */
expect fun subscriptionOrigin(url: String): String?

/** For labels in source rows, transfer screens, imports and server details. */
internal fun subscriptionHost(url: String): String =
    subscriptionOrigin(url)?.substringAfter("://") ?: "…"
