package com.nezhahq.agent.core.task

import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteCapabilityPolicyTest {
    @Test
    fun taskTypesMapToExpectedCapabilities() {
        assertEquals(
            RemoteCapability.SHELL,
            RemoteCapabilityPolicy.requiredCapability(TaskTypes.COMMAND)
        )
        assertEquals(
            RemoteCapability.SHELL,
            RemoteCapabilityPolicy.requiredCapability(TaskTypes.TERMINAL)
        )
        assertEquals(
            RemoteCapability.FILE_MANAGER,
            RemoteCapabilityPolicy.requiredCapability(TaskTypes.FILE_MANAGER)
        )
        assertEquals(
            RemoteCapability.NAT,
            RemoteCapabilityPolicy.requiredCapability(TaskTypes.NAT)
        )
        assertNull(RemoteCapabilityPolicy.requiredCapability(TaskTypes.HTTP_GET))
    }

    @Test
    fun capabilitiesAreDeniedByDefaultAndGrantedIndependently() {
        val defaults = RemoteCapabilities()
        assertNotNull(RemoteCapabilityPolicy.denialReason(TaskTypes.COMMAND, defaults))
        assertNotNull(RemoteCapabilityPolicy.denialReason(TaskTypes.FILE_MANAGER, defaults))
        assertNotNull(RemoteCapabilityPolicy.denialReason(TaskTypes.NAT, defaults))

        val fileManagerOnly = RemoteCapabilities(fileManagerEnabled = true)
        assertNull(
            RemoteCapabilityPolicy.denialReason(TaskTypes.FILE_MANAGER, fileManagerOnly)
        )
        assertNotNull(RemoteCapabilityPolicy.denialReason(TaskTypes.COMMAND, fileManagerOnly))
        assertNotNull(RemoteCapabilityPolicy.denialReason(TaskTypes.NAT, fileManagerOnly))
    }

    @Test fun mutationsRequireTheMasterSwitchWorkDirectoryAndTheirOwnGrant() {
        val old = RemoteCapabilities(shellEnabled = true, fileManagerEnabled = true, natEnabled = true)
        assertNotNull(RemoteCapabilityPolicy.denialReason(TaskTypes.REPORT_CONFIG, old))
        val write = old.withCapability(RemoteCapability.MCP_WRITE, true)
        assertFalse(write.isEnabled(RemoteCapability.MCP_WRITE))
        val scoped = write.copy(mcpWorkDirectory = "/storage/emulated/0/Download/work")
        assertTrue(scoped.isEnabled(RemoteCapability.MCP_WRITE))
        assertFalse(scoped.isEnabled(RemoteCapability.MCP_DELETE))
        val recursiveOnly = scoped.withCapability(RemoteCapability.MCP_RECURSIVE_DELETE, true)
        assertFalse(recursiveOnly.isEnabled(RemoteCapability.MCP_RECURSIVE_DELETE))
        val full = recursiveOnly.withCapability(RemoteCapability.MCP_DELETE, true)
        assertTrue(full.isEnabled(RemoteCapability.MCP_RECURSIVE_DELETE))
        val closed = full.withCapability(RemoteCapability.FILE_MANAGER, false)
        assertFalse(closed.isEnabled(RemoteCapability.MCP_WRITE))
        assertFalse(closed.isEnabled(RemoteCapability.MCP_DELETE))
        assertFalse(closed.isEnabled(RemoteCapability.MCP_RECURSIVE_DELETE))
        val queryOnly = RemoteCapabilities().withCapability(RemoteCapability.CONFIG_QUERY, true)
        assertNull(RemoteCapabilityPolicy.denialReason(TaskTypes.REPORT_CONFIG, queryOnly))
        assertFalse(queryOnly.isEnabled(RemoteCapability.FILE_MANAGER))
    }
}
