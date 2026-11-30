package com.nezhahq.agent.service

import com.google.gson.JsonParser
import com.nezhahq.agent.core.model.AgentConfig
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.task.TaskTypes
import org.junit.Assert.*
import org.junit.Test
import proto.Nezha.Task

class RemoteConfigQueryTest {
    private val sentinel = "sensitive-" + java.util.UUID.randomUUID()
    private val task = Task.newBuilder().setType(TaskTypes.REPORT_CONFIG).setId(-2L).setData(sentinel).build()
    private val grants = RemoteCapabilities(shellEnabled = true, configQueryEnabled = true, mcpWorkDirectory = "/$sentinel")
    private val config = AgentConfig("panel.example", 443, sentinel, "id-\"quoted\"", true, true)

    @Test fun approvedReportsContainOnlyThePublicFieldsAndUseLiveGrants() {
        for ((server, expected) in listOf("panel.example" to "panel.example:443", "2001:db8::7" to "[2001:db8::7]:443",
            "[2001:db8::7]" to "[2001:db8::7]:443", "127.0.0.1" to "127.0.0.1:443")) {
            val result = RemoteConfigQuery.report(task, config.copy(server = server), grants, true)
            assertTrue(result.data, result.successful)
            assertEquals(task.id, result.id)
            assertEquals(task.type, result.type)
            val json = JsonParser.parseString(result.data).asJsonObject
            assertEquals(setOf("server", "uuid", "tls", "insecure_tls", "disable_command_execute", "disable_nat"),
                json.keySet())
            assertEquals(expected, json.get("server").asString)
            assertEquals(config.uuid, json.get("uuid").asString)
            assertTrue(json.get("tls").asBoolean)
            assertFalse(json.get("insecure_tls").asBoolean)
            assertFalse(json.get("disable_command_execute").asBoolean)
            assertTrue(json.get("disable_nat").asBoolean)
            assertFalse(result.data.contains(sentinel))
        }
    }

    @Test fun missingSnapshotsPlaintextAndRevokedGrantsReturnFixedFailures() {
        val failures = listOf(
            RemoteConfigQuery.report(task, null, grants, true),
            RemoteConfigQuery.report(task, config.copy(useTls = false), grants, true),
            RemoteConfigQuery.report(task, config, grants, false),
            RemoteConfigQuery.report(task, config, config.remoteCapabilities, true),
            RemoteConfigQuery.report(task, config.copy(server = "$sentinel@panel.example"), grants, true)
        )
        for (failure in failures) {
            assertFalse(failure.data, failure.successful)
            assertFalse(failure.data.contains(sentinel))
            assertFalse(failure.data.contains(config.uuid))
            assertFalse(failure.data.contains(config.server))
            assertTrue(failure.data.length < 100)
        }
    }

    @Test fun outputBudgetCountsEscapedUtf8AndProtobufEnvelope() {
        assertTrue(RemoteConfigQuery.report(task, config.copy(uuid = "界".repeat(5000)), grants, true).successful)
        assertFalse(RemoteConfigQuery.report(task, config.copy(uuid = "界".repeat(5500)), grants, true).successful)
        assertFalse(RemoteConfigQuery.report(task, config.copy(uuid = "\u0002".repeat(3000)), grants, true).successful)
    }

    @Test fun accidentalCredentialReuseInPublicValuesIsDeniedBeforeJsonEncoding() {
        for (unsafe in listOf(config.copy(uuid = "id-$sentinel"), config.copy(server = "$sentinel.example"),
            config.copy(secret = "x", uuid = "id-x"), config.copy(secret = "panel.example:443"))) {
            val report = RemoteConfigQuery.report(task, unsafe, grants, true)
            assertFalse(report.successful)
            assertEquals("Current configuration is unavailable.", report.data)
        }
        // The letter 's' occurs in a JSON field name. Neither public value below contains it.
        assertTrue(RemoteConfigQuery.report(task, config.copy(secret = "s", server = "a.example", uuid = "id"),
            grants, true).successful)
    }
}
