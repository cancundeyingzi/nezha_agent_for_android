package com.nezhahq.agent.mcp.workspace

/** Authority for one operation in the local directory selected at admission. */
internal class R2WorkspaceAccess(
    val files: WorkspaceFiles,
    val check: () -> Unit,
    val claim: (() -> Unit) -> Unit
)
