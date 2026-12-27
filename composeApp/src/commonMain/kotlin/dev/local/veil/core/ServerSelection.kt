package dev.local.veil.core

/** Restore by ID only. A matching display name or list position is not a saved choice. */
internal fun resolveSavedServer(
    selectedId: String?,
    servers: List<ProxyConfig>,
    groups: List<ServerGroup>,
): ProxyConfig? {
    if (selectedId.isNullOrBlank()) return null
    val group = groups.firstOrNull { it.id == selectedId }
    if (group != null) return group.representative(servers)
    return servers.firstOrNull { it.id == selectedId }
}

/** An explicit first import may seed the selection. Refreshes and deletions never do. */
internal fun selectionAfterImport(
    selectedId: String?,
    servers: List<ProxyConfig>,
    groups: List<ServerGroup>,
    wasEmpty: Boolean,
    replaceSource: Boolean,
): String? {
    if (selectedId == null && wasEmpty && !replaceSource) {
        return servers.firstOrNull { it.isUsable && !it.isPlaceholder }?.id
    }
    return resolveSavedServer(selectedId, servers, groups)?.id
}
