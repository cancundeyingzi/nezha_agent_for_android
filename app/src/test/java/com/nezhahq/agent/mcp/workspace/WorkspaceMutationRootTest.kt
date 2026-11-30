package com.nezhahq.agent.mcp.workspace

import com.nezhahq.agent.BuildConfig
import java.io.File
import java.util.UUID
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceMutationRootTest {
    private val pkg = BuildConfig.APPLICATION_ID

    @Test fun bothSidesAcceptOnlyTheDedicatedDirectoryWithinApplicationData() {
        for (files in listOf("/data/user/0/$pkg/files", "/data/user/10/$pkg/files", "/data/data/$pkg/files")) {
            val workspace = File(files, "mcp-workspace")
            for (path in listOf("$files/mcp-workspace", "$files/mcp-workspace/projects")) {
                assertTrue(WorkspaceMutationRoot.helper(path).dedicated)
                assertTrue(WorkspaceMutationRoot.parent(path, workspace).dedicated)
                assertThrows(WorkspaceFailure::class.java) { WorkspaceMutationRoot.parent(path, null) }
                assertThrows(WorkspaceFailure::class.java) { WorkspaceMutationRoot.parent(path, File(files, "other")) }
            }
        }
        for (path in listOf("/data/user/0/$pkg", "/data/user/-1/$pkg/files/mcp-workspace",
            "/data/user/00/$pkg/files/mcp-workspace", "/data/user/0/other.app/files/mcp-workspace",
            "/data/user/0/$pkg/files", "/data/user/0/$pkg/cache/mcp-workspace", "/data/data/$pkg/files/mcp-workspace2",
            "/data/data/$pkg/files/mcp-workspace/../elsewhere", "/data/data/$pkg/files/mcp-workspace/${STAGE_PREFIX}registry",
            "/storage/emulated/0/Android/data/$pkg/files/mcp-workspace", "/storage/emulated/0", "/data/local/tmp")) {
            assertThrows(path, WorkspaceFailure::class.java) { WorkspaceMutationRoot.helper(path) }
        }
        assertFalse(WorkspaceMutationRoot.helper("/storage/emulated/0/Download/project").dedicated)
    }

    @Test fun onlyCanonicalRandomStageNamesCanBeRegisteredOrCreated() {
        val valid = STAGE_PREFIX + UUID.randomUUID().toString()
        assertTrue(isWorkspaceStageName(valid))
        for (name in listOf(valid.uppercase(), "$valid/child", "foo/$valid", valid.dropLast(1),
            "${STAGE_PREFIX}1-1-1-1-1", "${STAGE_PREFIX}registry")) assertFalse(isWorkspaceStageName(name))
    }
}
