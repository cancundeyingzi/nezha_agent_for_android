package com.nezhahq.agent.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ConfigurationOperationToken(val generation: Long)

internal class ConfigurationOperationObsoleteException :
    CancellationException("Configuration operation was superseded by reset")

/** Shared by every configuration UI and its reset owner. Blocking repository work runs on IO. */
internal class ConfigurationAccessCoordinator {
    private val admission = Any()
    private val storage = Mutex()
    private var generation = 0L
    private var resetting = false

    fun capture(): ConfigurationOperationToken? = synchronized(admission) {
        if (resetting) null else ConfigurationOperationToken(generation)
    }

    fun isCurrent(token: ConfigurationOperationToken): Boolean = synchronized(admission) {
        !resetting && token.generation == generation
    }

    /** Invalidates queued operations without blocking main on a repository operation already on IO. */
    fun beginReset(): Long = synchronized(admission) {
        check(!resetting)
        resetting = true
        ++generation
    }

    suspend fun <T> execute(token: ConfigurationOperationToken, operation: () -> T): T = storage.withLock {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(token)) throw ConfigurationOperationObsoleteException()
        // Reset must acquire this same mutex before clearing storage, including authorization updates.
        operation()
    }

    suspend fun awaitPreviousOperations(resetGeneration: Long) = storage.withLock {
        checkReset(resetGeneration)
    }

    suspend fun <T> resetStorage(resetGeneration: Long, operation: () -> T): T = storage.withLock {
        currentCoroutineContext().ensureActive()
        checkReset(resetGeneration)
        operation()
    }

    fun finishReset(resetGeneration: Long) = synchronized(admission) {
        check(resetting && generation == resetGeneration)
        resetting = false
    }

    private fun checkReset(resetGeneration: Long) = synchronized(admission) {
        check(resetting && generation == resetGeneration)
    }
}
