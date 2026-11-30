package com.nezhahq.agent.util

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File

/** Called on an IO dispatcher. Creation is requested only by the local directory shortcut. */
internal fun privateMcpWorkspace(context: Context, create: Boolean = false): File {
    val workspace = File(context.filesDir, "mcp-workspace")
    if (create) {
        workspace.mkdir()
        check(OsConstants.S_ISDIR(Os.lstat(workspace.absolutePath).st_mode)) { "Private MCP directory is unavailable." }
    }
    return workspace
}
