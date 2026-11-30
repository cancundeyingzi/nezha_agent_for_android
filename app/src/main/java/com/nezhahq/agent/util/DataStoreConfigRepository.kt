package com.nezhahq.agent.util

import android.content.Context
import android.os.Build
import com.nezhahq.agent.core.config.ConfigRepository
import com.nezhahq.agent.core.config.StorageStatus
import com.nezhahq.agent.core.mcp.McpFsPath
import com.nezhahq.agent.core.model.AgentConfig
import com.nezhahq.agent.core.model.AutoStartState
import com.nezhahq.agent.core.model.ConnectionDraft
import com.nezhahq.agent.core.model.KeepAliveSettings
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.core.model.SimulatorDraft
import com.nezhahq.agent.core.model.SimulatedDeviceConfig
import com.nezhahq.agent.core.platform.VpnTrafficCompatibility
import java.io.IOException

/** Synchronous reads are memory-only; initialization and writes are explicit IO operations. */
class DataStoreConfigRepository(context: Context) : ConfigRepository {
    private val context = context.applicationContext

    override fun initializeStorage(retry: Boolean): StorageStatus = ConfigStore.initialize(context, retry)
    override fun storageStatus(): StorageStatus = ConfigStore.status(context)
    override fun resetStorage(): Boolean = ConfigStore.resetConfigurationStorage(context)

    override fun loadAgentConfig(): Result<AgentConfig> = runCatching {
        val current = ConfigStore.snapshot(context)
        check(current.status.isUsable) { "Configuration storage is unavailable." }
        val values = checkNotNull(current.document).values
        val draft = connection(values)
        AgentConfig(
            server = draft.server, port = draft.port, secret = draft.secret, uuid = draft.uuid,
            useTls = draft.useTls, rootMode = draft.rootMode,
            keepAlive = tools(values), remoteCapabilities = values.remoteCapabilities()
        )
    }

    override fun hasCompleteConnection(): Boolean = ConfigurationStorageCoordinator.hasCompleteConnection(values())
    override fun loadConnectionDraft(): ConnectionDraft = connection(values())
    override fun loadToolSettings(): KeepAliveSettings = tools(values())
    override fun loadRemoteCapabilities(): RemoteCapabilities = values().remoteCapabilities()
    override fun loadAutoStartState(): AutoStartState = values().let {
        AutoStartState(it.boolean("enable_auto_start"), it.boolean("has_shown_auto_start_prompt"))
    }
    override fun loadSimulatorDraft(): SimulatorDraft = values().let {
        SimulatorDraft(
            server = it.string("simulator_server", it.string("server")),
            port = it.int("simulator_port", it.int("port", 5555)),
            secret = it.string("simulator_secret", it.string("secret")),
            useTls = it.boolean("simulator_use_tls", it.boolean("use_tls", true)),
            threadCount = it.int("simulator_thread_count", SimulatedDeviceConfig.DEFAULT_THREAD_COUNT)
                .coerceIn(1, SimulatedDeviceConfig.MAX_THREAD_COUNT)
        )
    }

    private fun values(): ConfigurationValues = ConfigStore.snapshot(context).document?.values ?: ConfigurationValues.EMPTY
    private fun connection(values: ConfigurationValues): ConnectionDraft = ConnectionDraft(
        server = values.string("server"), port = values.int("port", 5555), secret = values.string("secret"),
        uuid = values.string("uuid"), useTls = values.boolean("use_tls", true), rootMode = values.boolean("root_mode")
    )
    private fun tools(values: ConfigurationValues): KeepAliveSettings = KeepAliveSettings(
        audio = values.boolean("enable_keep_alive_audio"), overlay = values.boolean("enable_float_window"),
        vpn = VpnTrafficCompatibility.normalize(values.boolean("enable_vpn_traffic"), Build.VERSION.SDK_INT)
    )
    override fun saveConnection(draft: ConnectionDraft): Result<Unit> = runCatching {
        requirePersisted(
            ConfigStore.saveConfig(
                context = context,
                server = draft.server,
                port = draft.port,
                secret = draft.secret,
                useTLS = draft.useTls,
                uuid = draft.uuid,
                rootMode = draft.rootMode
            ),
            "connection configuration"
        )
    }

    override fun saveToolSettings(settings: KeepAliveSettings): Result<Unit> = runCatching {
        requirePersisted(
            ConfigStore.saveToolSettings(
                context,
                settings.audio,
                settings.overlay,
                settings.vpn
            ),
            "tool settings"
        )
    }

    override fun saveRemoteCapability(
        capability: RemoteCapability,
        enabled: Boolean
    ): Result<Unit> = runCatching {
        requirePersisted(ConfigStore.setRemoteCapability(context, capability, enabled), "${capability.name.lowercase()} capability")
    }

    override fun saveMcpWorkDirectory(directory: String): Result<Unit> = runCatching {
        require(McpFsPath.isValidWorkDirectory(directory)) { "Invalid MCP work directory." }
        requirePersisted(ConfigStore.setMcpWorkDirectory(context, directory), "MCP work directory")
    }

    override fun saveAutoStart(enabled: Boolean): Result<Unit> = runCatching {
        requirePersisted(ConfigStore.setEnableAutoStart(context, enabled), "auto start")
    }

    override fun saveAutoStartPromptResult(enabled: Boolean): Result<Unit> = runCatching {
        requirePersisted(
            ConfigStore.saveAutoStartPromptResult(context, enabled),
            "auto start prompt result"
        )
    }

    override fun saveSimulator(draft: SimulatorDraft): Result<Unit> = runCatching {
        requirePersisted(
            ConfigStore.saveSimulatorConfig(
                context = context,
                server = draft.server,
                port = draft.port,
                secret = draft.secret,
                useTls = draft.useTls,
                threadCount = draft.threadCount
            ),
            "simulator configuration"
        )
    }

    private fun requirePersisted(persisted: Boolean, description: String) {
        if (!persisted) {
            throw IOException("Unable to persist $description.")
        }
    }
}

internal const val MCP_WORK_DIRECTORY_KEY = "mcp_work_directory"
internal val RemoteCapability.storageKey: String
    get() = when (this) {
        RemoteCapability.SHELL -> "enable_remote_command"
        RemoteCapability.FILE_MANAGER -> "enable_remote_file_manager"
        RemoteCapability.NAT -> "enable_remote_nat"
        RemoteCapability.MCP_WRITE -> "enable_mcp_write"
        RemoteCapability.MCP_DELETE -> "enable_mcp_delete"
        RemoteCapability.MCP_RECURSIVE_DELETE -> "enable_mcp_recursive_delete"
        RemoteCapability.CONFIG_QUERY -> "enable_remote_config_query"
    }

/** Neither of the legacy SharedPreferences formats ever exposed these local grants. */
internal fun ConfigurationValues.withoutNewRemoteGrants(): ConfigurationValues = ConfigurationValues.from(
    entries - listOf(RemoteCapability.MCP_WRITE.storageKey, RemoteCapability.MCP_DELETE.storageKey,
        RemoteCapability.MCP_RECURSIVE_DELETE.storageKey, RemoteCapability.CONFIG_QUERY.storageKey, MCP_WORK_DIRECTORY_KEY)
)

/** Missing keys in existing encrypted documents carry no additional permissions. */
internal fun ConfigurationValues.remoteCapabilities(): RemoteCapabilities {
    val directory = string(MCP_WORK_DIRECTORY_KEY).takeIf(McpFsPath::isValidWorkDirectory).orEmpty()
    return RemoteCapability.entries.fold(RemoteCapabilities(mcpWorkDirectory = directory)) { grants, capability ->
        grants.withCapability(capability, boolean(capability.storageKey))
    }
}
