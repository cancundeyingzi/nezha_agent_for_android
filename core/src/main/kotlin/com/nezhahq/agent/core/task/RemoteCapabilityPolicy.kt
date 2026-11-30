package com.nezhahq.agent.core.task

import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability

/** Pure mapping from wire task types to locally granted remote capabilities. */
object RemoteCapabilityPolicy {
    fun requiredCapability(taskType: Long): RemoteCapability? = when (taskType) {
        TaskTypes.COMMAND, TaskTypes.TERMINAL -> RemoteCapability.SHELL
        TaskTypes.FILE_MANAGER -> RemoteCapability.FILE_MANAGER
        TaskTypes.NAT -> RemoteCapability.NAT
        TaskTypes.REPORT_CONFIG -> RemoteCapability.CONFIG_QUERY
        else -> null
    }

    fun denialReason(
        taskType: Long,
        capabilities: RemoteCapabilities
    ): String? {
        val required = requiredCapability(taskType) ?: return null
        return if (capabilities.isEnabled(required)) null else required.denialMessage
    }
}
