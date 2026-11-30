package com.nezhahq.agent.executor

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class TerminalSessionOwner(private val capacity: Int = 2) {
    private val lock = Any()
    private val sessions = mutableSetOf<Owned>()
    private var opening = 0
    private var closing = false

    init { require(capacity > 0) }

    suspend fun open(factory: suspend () -> TerminalShell): TerminalShell {
        currentCoroutineContext().ensureActive()
        val retired = synchronized(lock) { sessions.filter { it.retiring } }
        for (session in retired) {
            try { session.close() } catch (_: Exception) { currentCoroutineContext().ensureActive() }
        }
        synchronized(lock) {
            check(!closing) { "Terminal runtime is closing" }
            if (sessions.size + opening >= capacity) throw IOException("Terminal process capacity is retained")
            opening++
        }
        var owned: Owned? = null
        var reserved = true
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                Owned(factory()).also { session ->
                    synchronized(lock) {
                        sessions += session
                        opening--
                        reserved = false
                    }
                    owned = session
                    session.installRetirementHandler()
                }
            }
            currentCoroutineContext().ensureActive()
            if (synchronized(lock) { closing }) throw TerminalShutdownPendingException()
            return checkNotNull(owned)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { owned?.close() } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
                Unit
            }
            throw failure
        } finally {
            synchronized(lock) { if (reserved) opening-- }
        }
    }

    fun beginShutdown() = synchronized(lock) { closing = true }

    suspend fun close() = withContext(NonCancellable) {
        beginShutdown()
        val retained = synchronized(lock) { sessions.toList() }
        val failures = mutableListOf<Throwable>()
        for (session in retained) {
            try { session.close() } catch (failure: Throwable) { failures += failure }
        }
        if (synchronized(lock) { opening != 0 || sessions.isNotEmpty() }) {
            val failure = TerminalShutdownPendingException(failures.firstOrNull())
            failures.drop(1).forEach(failure::addSuppressed)
            throw failure
        }
    }

    internal val retainedCount: Int get() = synchronized(lock) { sessions.size + opening }

    private inner class Owned(private val delegate: TerminalShell) : TerminalShell by delegate {
        private val closeMutex = Mutex()
        @Volatile var retiring = false
        private var closed = false

        // Install only after registration: an already-revoked shell may call back immediately.
        fun installRetirementHandler() { delegate.setRetirementHandler { close() } }

        override suspend fun close() = withContext(NonCancellable) {
            closeMutex.withLock {
                if (closed) return@withLock
                retiring = true
                delegate.close()
                closed = true
                synchronized(lock) { sessions -= this@Owned }
            }
        }
    }
}
