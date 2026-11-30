package com.nezhahq.agent.mcp.workspace

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceFileCoordinatorTest {
    @Test fun onlyProperDescendantsOutsideTheReservedNamespaceAreAddressable() {
        val root = "/storage/emulated/0/Download/work"
        assertEquals(listOf("文档", "a"), relativeComponents("$root/dir/../文档/a", root))
        for (path in listOf(root, "$root/../outside", "${root}2/a", "$root/.nezha-mcp-stage-uuid/a",
                "$root/.NEZHA-MCP-STAGE-uuid", "/sdcard/Download/work/a", "relative/path", "$root/a\u0000b")) {
            assertThrows(WorkspaceFailure::class.java) { relativeComponents(path, root) }
        }
    }

    @Test fun leasesProtectTargetsAndAncestorsAndReleaseExactlyOnce() {
        val root = "/storage/${UUID.randomUUID()}"
        val lease = WorkspaceFileCoordinator.acquire("$root/name")
        try {
            for (busy in listOf(root, "$root/Name", "$root/name/child")) {
                assertEquals("busy", assertThrows(WorkspaceFailure::class.java) {
                    WorkspaceFileCoordinator.acquire(busy)
                }.message)
            }
            WorkspaceFileCoordinator.acquire("$root/name2").close()
        } finally { lease.close() }
        WorkspaceFileCoordinator.acquire("$root/name").use {
            lease.close()
            assertThrows(WorkspaceFailure::class.java) { WorkspaceFileCoordinator.acquire(root) }
        }
        WorkspaceFileCoordinator.acquire(root).close()
    }

    @Test fun concurrentTransfersShareCapacityOnTheSameFilesystem() {
        WorkspaceFileCoordinator.reserveSpace(1L, 60, 100).use {
            assertEquals("insufficient_space", assertThrows(WorkspaceFailure::class.java) {
                WorkspaceFileCoordinator.reserveSpace(1L, 41, 100)
            }.message)
            WorkspaceFileCoordinator.reserveSpace(2L, 100, 100).close()
            WorkspaceFileCoordinator.reserveSpace(1L, 40, 100).close()
        }
        WorkspaceFileCoordinator.reserveSpace(1L, 100, 100).close()
    }

    @Test fun inodeIdentitySerializesAliasesEvenWhenTheAbsoluteSpellingsDiffer() {
        val top = WorkspaceNode(7, 100)
        val directory = WorkspaceNode(7, 101)
        val existing = WorkspaceNode(7, 102)
        val target = WorkspaceIdentity(directory, "file", existing, setOf(top, directory))
        WorkspaceFileCoordinator.acquire("/first/dir/file").use { upload ->
            upload.bind(target)
            for (alias in listOf(target.copy(name = "FILE", leaf = null), target.copy(parent = top, name = "link"),
                    WorkspaceIdentity(top, "directoryAlias", directory, setOf(top)))) {
                WorkspaceFileCoordinator.acquire("/otherMount/alias").use { mutation ->
                    assertEquals("busy", assertThrows(WorkspaceFailure::class.java) { mutation.bind(alias) }.message)
                }
            }
        }
    }
}
