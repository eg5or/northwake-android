package dev.local.veil.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ServerSelectionTest {
    private val saved = ProxyConfig(
        id = "saved", name = "North", address = "one.example.org", port = 443,
        proto = ProxyProtocol.VLESS, source = "alpha",
    )
    private val other = saved.copy(id = "other", address = "two.example.org")
    private val nodes = listOf(other, saved)
    private val manual = ServerGroup(
        id = "group", memberIds = nodes.map { it.id }, selectedId = saved.id,
        source = "alpha", sourceName = "Group",
    )

    @Test fun initialImportSelectsTheFirstSupportedRealServerOnly() {
        val placeholder = saved.copy(id = "notice", address = "0.0.0.0")
        val unsupported = saved.copy(id = "unsupported", proto = ProxyProtocol.TUIC, network = TransportNetwork.XHTTP)
        val profiles = listOf(placeholder, unsupported) + nodes
        assertEquals(other.id, selectionAfterImport(null, profiles, emptyList(), wasEmpty = true, replaceSource = false))
        assertNull(selectionAfterImport(null, profiles.take(2), emptyList(), wasEmpty = true, replaceSource = false))
        assertNull(selectionAfterImport(null, profiles, emptyList(), wasEmpty = false, replaceSource = false))
        assertNull(selectionAfterImport(null, profiles, emptyList(), wasEmpty = true, replaceSource = true))
    }

    @Test fun restoreRequiresAnExactIdEvenIfLabelsMatch() {
        assertEquals(saved, resolveSavedServer(saved.id, nodes, emptyList()))
        assertNull(resolveSavedServer(saved.id, listOf(other), emptyList()))
        assertNull(resolveSavedServer(null, nodes, emptyList()))
        assertNull(resolveSavedServer("missing", nodes, emptyList()))
        assertNull(resolveSavedServer("  ", nodes, emptyList()))
    }

    @Test fun refreshPreservesAnExistingIdAcrossReorderingAndCredentialChanges() {
        val fresh = listOf(other.copy(id = "new-1"), saved.copy(id = "new-2", uuid = "changed"))
        val refreshed = mergeImportedNodes(nodes.reversed(), fresh, "alpha", replaceSource = true)
        val id = selectionAfterImport(saved.id, refreshed, emptyList(), wasEmpty = false, replaceSource = true)
        assertEquals(saved.id, id)
        assertEquals("changed", resolveSavedServer(id, refreshed, emptyList())?.uuid)
    }

    @Test fun lossDoesNotSelectANameTwinOrAMatchingNodeInAnotherSubscription() {
        val otherSource = saved.copy(id = "different-source", source = "beta")
        val refreshed = mergeImportedNodes(nodes + otherSource, listOf(other), "alpha", replaceSource = true)
        val id = selectionAfterImport(saved.id, refreshed, emptyList(), wasEmpty = false, replaceSource = true)
        assertNull(id)
        assertNull(resolveSavedServer(id, refreshed, emptyList()))
        assertNull(selectionAfterImport(id, refreshed, emptyList(), wasEmpty = false, replaceSource = true))
        assertNull(selectionAfterImport(saved.id, refreshed, emptyList(), wasEmpty = true, replaceSource = false))
        assertEquals(other, resolveSavedServer(other.id, refreshed, emptyList()))
    }

    @Test fun missingManualGroupMemberDoesNotBecomeAReplacement() {
        val remaining = listOf(other)
        val group = manual.copy(id = "incoming", selectedId = other.id, memberIds = listOf(other.id))
        val refreshed = mergeImportedGroups(listOf(manual), listOf(group), "alpha", remaining, remaining)
        assertEquals(saved.id, refreshed.single().selectedId)
        assertNull(resolveSavedServer(manual.id, remaining, refreshed))
        assertNull(resolveSavedServer(manual.id, nodes, emptyList()))
        assertEquals(saved.address, resolveSavedServer(manual.id, nodes, listOf(manual))?.address)
    }

    @Test fun automaticGroupMayStillUseAnAvailableMember() {
        val automatic = manual.copy(kind = GroupKind.URLTEST)
        val resolved = resolveSavedServer(automatic.id, listOf(other), listOf(automatic))
        assertEquals(automatic.id, resolved?.id)
        assertEquals(other.address, resolved?.address)
    }
}
