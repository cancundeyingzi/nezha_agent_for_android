package com.nezhahq.agent.service

import com.nezhahq.agent.core.config.ConfigRepository
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability

/** Publishes durable grants before a save returns, independently of the Service and ViewModel. */
internal class LiveRemoteCapabilities(private val repository: ConfigRepository) : ConfigRepository by repository {
    private val lock = Any()
    private val listeners = mutableSetOf<(RemoteCapabilities) -> Unit>()
    @Volatile var current: RemoteCapabilities? = null
        private set

    override fun saveRemoteCapability(capability: RemoteCapability, enabled: Boolean): Result<Unit> =
        synchronized(lock) {
            val previous = runCatching { repository.loadRemoteCapabilities() }.getOrElse { return Result.failure(it) }
            repository.saveRemoteCapability(capability, enabled).onSuccess {
                publish(previous.withCapability(capability, enabled))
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
        current = updated
        listeners.forEach { it(updated) }
    }
}
