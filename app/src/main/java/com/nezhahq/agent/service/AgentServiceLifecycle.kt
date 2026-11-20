package com.nezhahq.agent.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class AgentStopPhase { NONE, STOPPING, PENDING, STOPPED }

data class AgentStopState(val phase: AgentStopPhase = AgentStopPhase.NONE, val requestId: Long = 0) {
    val blocksStart: Boolean get() = phase == AgentStopPhase.STOPPING || phase == AgentStopPhase.PENDING
}

internal class AgentStopRequest internal constructor(val id: Long) {
    internal val outcome = MutableStateFlow<Result<Unit>?>(null)
    internal var deadline: Job? = null
    suspend fun await() = outcome.first { it != null }!!.getOrThrow()
}

/** Fences queued start commands and owns teardown for every created Service instance. */
internal class AgentServiceLifecycle(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val stopTimeoutMillis: Long = 30_000,
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
    private val onCleanupFailure: (Throwable) -> Unit = {}
) {
    internal class Session {
        internal var destroying = false
    }

    private val lock = Any()
    private var sequence = 0L
    private var lastDispatched = 0L
    private var stoppedThrough = 0L
    private var allowStickyRecovery = true
    private val sessions = LinkedHashSet<Session>()
    private var current: Session? = null
    private var stopping: AgentStopRequest? = null
    private var resetBlocked = false
    private val mutable = MutableStateFlow(AgentStopState())
    val state = mutable.asStateFlow()
    private val shutdowns = RuntimeShutdownGate(scope, retryDelay) { failure ->
        synchronized(lock) { stopping?.let { pending(it, failure) } }
        onCleanupFailure(failure)
    }

    fun blockForReset(blocked: Boolean) = synchronized(lock) { resetBlocked = blocked }

    fun start(requireRunning: Boolean = false, send: (Long) -> Boolean): Boolean = synchronized(lock) {
        if (resetBlocked || stopping != null || (requireRunning && current == null)) return false
        val commandId = ++sequence
        if (!send(commandId)) return false
        lastDispatched = commandId
        true
    }

    /** Only a start accepted after the last stop may reactivate sticky recovery. */
    fun acceptsCommand(session: Session, commandId: Long?): Boolean = synchronized(lock) {
        if (session !== current || resetBlocked || stopping != null) return false
        if (commandId == null) return allowStickyRecovery
        if (commandId <= stoppedThrough || commandId > lastDispatched) return false
        allowStickyRecovery = true
        mutable.value = AgentStopState()
        true
    }

    fun onCreated(): Session = synchronized(lock) {
        Session().also { sessions.add(it); current = it }
    }

    fun onDestroyed(session: Session, cleanup: suspend () -> Unit) {
        synchronized(lock) {
            if (session !in sessions || session.destroying) return
            session.destroying = true
            if (current === session) current = null
            val completion = shutdowns.submit(cleanup)
            completion.invokeOnCompletion { failure ->
                if (failure == null) synchronized(lock) {
                    sessions.remove(session)
                    completeIfIdle()
                }
            }
        }
    }

    fun requestStop(send: () -> Unit): AgentStopRequest = synchronized(lock) {
        stopping?.takeIf { mutable.value.phase == AgentStopPhase.STOPPING }?.let { return it }
        val request = stopping ?: AgentStopRequest(++sequence).also { stopping = it }
        stoppedThrough = lastDispatched
        allowStickyRecovery = false
        request.outcome.value = null
        mutable.value = AgentStopState(AgentStopPhase.STOPPING, request.id)
        try {
            send()
            completeIfIdle()
        } catch (failure: Throwable) {
            pending(request, failure)
        }
        if (stopping === request && request.outcome.value == null) {
            request.deadline?.cancel()
            request.deadline = scope.launch(start = CoroutineStart.LAZY) {
                delay(stopTimeoutMillis)
                synchronized(lock) {
                    if (stopping === request && request.outcome.value == null) {
                        pending(request, IllegalStateException("探针退出尚未确认，请重试停止"))
                    }
                }
            }.also { it.start() }
        }
        request
    }

    suspend fun awaitPreviousShutdown() = shutdowns.awaitIdle()

    private fun pending(request: AgentStopRequest, failure: Throwable) {
        if (stopping !== request) return
        request.deadline?.cancel()
        mutable.value = AgentStopState(AgentStopPhase.PENDING, request.id)
        request.outcome.value = Result.failure(failure)
    }

    private fun completeIfIdle() {
        val request = stopping ?: return
        if (sessions.isNotEmpty()) return
        stopping = null
        request.deadline?.cancel()
        mutable.value = AgentStopState(AgentStopPhase.STOPPED, request.id)
        request.outcome.value = Result.success(Unit)
    }
}
