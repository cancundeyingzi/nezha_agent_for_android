package com.nezhahq.agent.service

import com.nezhahq.agent.core.config.ConfigRepository
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability

/** Publishes durable grants before a save returns, independently of the Service and ViewModel. */
internal class LiveRemoteCapabilities(private val repository: ConfigRepository) : ConfigRepository by repository {
    private val lock = Any()
    private val listeners = mutableSetOf<(RemoteCapabilities) -> Unit>()
    private val workspaceEpochs = mutableMapOf<RemoteCapability, Long>()
    fun workspaceEpoch(capability: RemoteCapability): Long = synchronized(lock) { workspaceEpochs[capability] ?: 0 }
    @Volatile var current: RemoteCapabilities? = null
        private set

    override fun saveRemoteCapability(capability: RemoteCapability, enabled: Boolean): Result<Unit> =
        saveAndPublish { repository.saveRemoteCapability(capability, enabled) }

    override fun saveMcpWorkDirectory(directory: String): Result<Unit> =
        saveAndPublish { repository.saveMcpWorkDirectory(directory) }

    private fun saveAndPublish(save: () -> Result<Unit>): Result<Unit> = synchronized(lock) {
        save().mapCatching {
            // Read the verified, memory-only snapshot while this save still owns publication.
            publish(repository.loadRemoteCapabilities())
        }
    }

    /** The final local commit must be short and must not acquire a session lock held by its caller. */
    fun claim(fallback: RemoteCapabilities, validate: (RemoteCapabilities) -> Unit, action: () -> Unit) {
        synchronized(lock) {
            validate(current ?: fallback)
            action()
        }
    }

    override fun resetStorage(): Boolean = synchronized(lock) {
        repository.resetStorage().also { if (it) publish(RemoteCapabilities()) }
    }

    /** Listeners may mark revocations synchronously. Job cancellation and joining belong to the runtime. */
    fun observeRevocations(listener: (RemoteCapabilities) -> Unit): AutoCloseable {
        synchronized(lock) { listeners.add(listener) }
        return AutoCloseable { synchronized(lock) { listeners.remove(listener) } }
    }

    private fun publish(updated: RemoteCapabilities) {
        if (current == updated) return
        for (capability in listOf(RemoteCapability.FILE_MANAGER, RemoteCapability.MCP_WRITE,
                                  RemoteCapability.MCP_DELETE, RemoteCapability.MCP_RECURSIVE_DELETE)) {
            if (current?.mcpWorkDirectory != updated.mcpWorkDirectory || !updated.isEnabled(capability)) {
                workspaceEpochs[capability] = (workspaceEpochs[capability] ?: 0) + 1
            }
        }
        current = updated
        listeners.forEach { it(updated) }
    }
}
