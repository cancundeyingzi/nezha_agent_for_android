package com.nezhahq.agent.core.mcp

import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.core.task.TaskTypes

enum class McpTaskFamily(val taskType: Long, val capability: RemoteCapability) {
    EXEC(TaskTypes.EXEC, RemoteCapability.SHELL),
    FS_LIST(TaskTypes.FS_LIST, RemoteCapability.FILE_MANAGER),
    FS_READ(TaskTypes.FS_READ, RemoteCapability.FILE_MANAGER),
    FS_WRITE(TaskTypes.FS_WRITE, RemoteCapability.MCP_WRITE),
    FS_DELETE(TaskTypes.FS_DELETE, RemoteCapability.MCP_DELETE)
}

/** R1 families installed in the Runtime's dedicated, registration-scoped MCP dispatcher. */
object McpPolicy {
    fun family(taskType: Long): McpTaskFamily? = when (taskType) {
        TaskTypes.EXEC -> McpTaskFamily.EXEC
        TaskTypes.FS_LIST -> McpTaskFamily.FS_LIST
        TaskTypes.FS_READ -> McpTaskFamily.FS_READ
        TaskTypes.FS_WRITE -> McpTaskFamily.FS_WRITE
        TaskTypes.FS_DELETE -> McpTaskFamily.FS_DELETE
        else -> null
    }

    fun requiredCapability(taskType: Long): RemoteCapability? = family(taskType)?.capability

    /** Call both at routing and immediately before execution; this function never caches grants. */
    fun denial(taskType: Long, capabilities: RemoteCapabilities): McpBusinessError? {
        val required = requiredCapability(taskType) ?: return null
        if (capabilities.isEnabled(required)) return null
        return McpBusinessError(McpErrorCode.PERMISSION_DENIED, required.denialMessage)
    }
}
