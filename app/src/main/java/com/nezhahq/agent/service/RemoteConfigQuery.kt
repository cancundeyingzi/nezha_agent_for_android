package com.nezhahq.agent.service

import com.google.gson.stream.JsonWriter
import com.nezhahq.agent.core.model.AgentConfig
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.mcp.BoundedUtf8Writer
import proto.Nezha.Task
import proto.Nezha.TaskResult
import java.net.URI

/** Synchronous, bounded projection of the configuration used by this authenticated registration. */
internal object RemoteConfigQuery {
    const val TIMEOUT_MILLIS = 5_000L
    private const val MAX_RESULT_BYTES = 16 * 1024
    private const val UNAVAILABLE = "Current configuration is unavailable."

    fun report(task: Task, config: AgentConfig?, grants: RemoteCapabilities, verifiedTls: Boolean): TaskResult {
        if (task.type != TaskTypes.REPORT_CONFIG || config == null) return buildFailedTaskResult(task, UNAVAILABLE)
        if (!grants.configQueryEnabled) return buildFailedTaskResult(task, RemoteCapability.CONFIG_QUERY.denialMessage)
        if (!verifiedTls || !config.useTls) return buildFailedTaskResult(task, "Configuration queries require verified TLS.")
        if (config.server.length > MAX_RESULT_BYTES || config.uuid.length > MAX_RESULT_BYTES) {
            return buildFailedTaskResult(task, UNAVAILABLE)
        }
        // These are the only user-supplied values released. A locally copied credential must
        // not become public simply because it was also entered as a UUID or part of a host.
        if (config.uuid.contains(config.secret)) return buildFailedTaskResult(task, UNAVAILABLE)
        return try {
            // The host-component constructor handles both bare and already bracketed IPv6.
            val address = URI(null, null, config.server, config.port, null, null, null)
            require(address.host != null && address.rawUserInfo == null && address.rawPath.isNullOrEmpty() &&
                address.rawQuery == null && address.rawFragment == null && address.port == config.port)
            if (address.rawAuthority.contains(config.secret)) return buildFailedTaskResult(task, UNAVAILABLE)
            val writer = BoundedUtf8Writer(MAX_RESULT_BYTES)
            JsonWriter(writer).use { json ->
                json.beginObject()
                json.name("server").value(address.rawAuthority)
                json.name("uuid").value(config.uuid)
                json.name("tls").value(config.useTls)
                json.name("insecure_tls").value(false)
                json.name("disable_command_execute").value(!grants.shellEnabled)
                json.name("disable_nat").value(!grants.natEnabled)
                json.endObject()
            }
            val result = TaskResult.newBuilder().setId(task.id).setType(task.type)
                .setSuccessful(true).setData(writer.content()).build()
            if (result.serializedSize <= MAX_RESULT_BYTES) result else buildFailedTaskResult(task, UNAVAILABLE)
        } catch (_: Exception) {
            // Invalid endpoint format or size must never echo credentials, paths or parsing details.
            buildFailedTaskResult(task, UNAVAILABLE)
        }
    }
}
