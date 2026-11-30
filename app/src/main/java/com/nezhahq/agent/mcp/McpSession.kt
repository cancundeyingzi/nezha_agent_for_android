package com.nezhahq.agent.mcp

import com.nezhahq.agent.core.mcp.McpAdmissionResult
import com.nezhahq.agent.core.mcp.McpBusinessError
import com.nezhahq.agent.core.mcp.McpErrorCode
import com.nezhahq.agent.core.mcp.McpLease
import com.nezhahq.agent.core.mcp.McpLimits
import com.nezhahq.agent.core.mcp.McpPolicy
import com.nezhahq.agent.core.mcp.McpTaskAdmission
import com.nezhahq.agent.core.mcp.FsDeleteResult
import com.nezhahq.agent.core.mcp.FsWriteResult
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.service.RemoteConfigQuery
import com.nezhahq.agent.mcp.transport.OwnedMcpResult
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.selectUnbiased
import kotlinx.coroutines.supervisorScope
import proto.Nezha.Task
import proto.Nezha.TaskResult

internal fun interface McpTaskBackend {
    suspend fun execute(
        task: Task,
        capabilities: RemoteCapabilities,
        reserveResult: suspend (Long) -> AutoCloseable
    ): OwnedMcpResult
}

internal interface McpMutationPermit {
    val deletedCount: Int
    fun check()
    fun requireRecursiveDelete()
    fun removeOne(action: () -> Unit)
    fun commit(action: () -> Unit)
    fun allowRemoteDelete(final: Boolean, claim: () -> Unit)
    fun confirmRemoteDelete(final: Boolean)
    fun rejectRemoteDelete()
    fun remoteDeleteUnconfirmed()
}

internal fun interface McpMutationBackend {
    suspend fun execute(task: Task, capabilities: RemoteCapabilities, permit: McpMutationPermit,
                        reserveResult: suspend (Long) -> AutoCloseable): OwnedMcpResult
}

/** All requests, children, results and waiters belong to one RequestTask registration. */
internal class McpSession(
    streamScope: CoroutineScope,
    private val capabilities: () -> RemoteCapabilities,
    private val backend: McpTaskBackend,
    internal val admission: McpTaskAdmission = McpTaskAdmission(),
    private val encoder: McpResultEncoder = McpResultEncoder(),
    private val mutations: McpMutationBackend? = null
) : AutoCloseable {
    private val lock = Any()
    private val sessionJob = SupervisorJob(streamScope.coroutineContext[Job])
    private val scope = CoroutineScope(streamScope.coroutineContext + sessionJob)
    private val reservations = McpResultReservations(admission)
    private val outgoing = Channel<OwnedMcpResult>(RESULT_CHANNEL_CAPACITY, onUndeliveredElement = { it.close() })
    private val entries = mutableSetOf<Entry>()
    private class ConfigRequest(val id: Long, val epoch: Long, val started: Long = System.nanoTime())
    private class ConfigReply(val query: ConfigRequest, val result: TaskResult)
    private val queries = Channel<ConfigReply>(Channel.RENDEZVOUS)
    private var queryActive = false
    private var configEpoch = 0L
    private var closed = false

    /** No request queue: either acquire now or send a small, budgeted rejection in the intake job. */
    suspend fun handle(task: Task) {
        currentCoroutineContext().ensureActive()
        val family = McpPolicy.family(task.type)
        if (family == null) {
            sendOwned(small { encoder.unsupported(task.id, task.type) })
            return
        }
        McpPolicy.denial(task.type, capabilities())?.let {
            sendOwned(small { encoder.businessError(task.id, task.type, it) })
            return
        }
        val requestBytes = utf8BytesUpTo(task.data, McpLimits.MAX_REQUEST_BYTES)
        if (requestBytes > McpLimits.MAX_REQUEST_BYTES) {
            sendOwned(small {
                encoder.parseFailure(task.id, task.type, McpParseIssue(McpParseCategory.REQUEST_TOO_LARGE))
            })
            return
        }
        val intake = synchronized(lock) {
            if (closed || !sessionJob.isActive) return
            // Registration and revocation linearize under this lock, using the live grant.
            val granted = capabilities()
            val denial = McpPolicy.denial(task.type, granted)
            if (denial != null) Intake.Rejected(denial)
            else when (val acquired = admission.tryAcquire(family, requestBytes)) {
                is McpAdmissionResult.Admitted -> {
                    val entry = Entry(task, acquired.lease, granted)
                    entries += entry
                    val coordinator = scope.launch(start = CoroutineStart.LAZY) { coordinate(entry) }
                    coordinator.invokeOnCompletion {
                        entry.requestLease.close()
                        entry.result.getAndSet(null)?.close()
                        synchronized(lock) { entries.remove(entry) }
                    }
                    Intake.Accepted(coordinator)
                }
                is McpAdmissionResult.Busy -> Intake.Rejected(
                    McpBusinessError(McpErrorCode.BUSY, "MCP task capacity is busy")
                )
                McpAdmissionResult.InvalidRequestSize -> error("MCP request size was already checked")
            }
        }
        when (intake) {
            is Intake.Accepted -> intake.coordinator.start()
            is Intake.Rejected -> sendOwned(small { encoder.businessError(task.id, task.type, intake.error) })
        }
    }

    /** Cancel only disabled backend children. Never wait for result budgets or the network here. */
    suspend fun revokeDisabled(readGrants: () -> RemoteCapabilities) {
        val children = markDisabled(readGrants)
        children.forEach(Job::cancel)
        children.joinAll()
    }

    /** Mark before a subsequent grant can be published, even if cleanup must run asynchronously. */
    fun markDisabled(readGrants: () -> RemoteCapabilities): List<Job> = synchronized(lock) {
        val updated = readGrants()
        if (!updated.configQueryEnabled) configEpoch++
        entries.mapNotNull { entry ->
            if (!updated.isEnabled(RemoteCapability.MCP_RECURSIVE_DELETE)) entry.recursiveGrant = false
            if (entry.published || entry.committed) null else entry.denial(updated)?.let { entry.child }
        }
    }

    /** Caller owns the session lock. A committed operation keeps its receipt through later grant changes. */
    private fun Entry.denial(grants: RemoteCapabilities): McpBusinessError? {
        if (committed) return null
        if (revoked == null) revoked = if (isMutation && grants.mcpWorkDirectory != directory) {
            McpBusinessError(McpErrorCode.PERMISSION_DENIED, "Workspace changed")
        } else if (recursive && (!recursiveGrant || !grants.isEnabled(RemoteCapability.MCP_RECURSIVE_DELETE))) {
            McpBusinessError(McpErrorCode.PERMISSION_DENIED, RemoteCapability.MCP_RECURSIVE_DELETE.denialMessage)
        } else McpPolicy.denial(task.type, grants)
        return revoked
    }

    private fun mutationPermit(entry: Entry) = object : McpMutationPermit {
        override val deletedCount: Int get() = synchronized(lock) { entry.deletedCount }

        private fun requireActive() {
            if (closed || !sessionJob.isActive || entry.child?.isActive != true || entry.committed ||
                entry.denial(capabilities()) != null) throw CancellationException("Mutation registration is no longer active")
        }

        override fun check() = synchronized(lock) { requireActive() }

        override fun requireRecursiveDelete() = synchronized(lock) {
            entry.recursive = true
            requireActive()
        }

        override fun removeOne(action: () -> Unit) = synchronized(lock) {
            requireActive()
            require(entry.recursive)
            action()
            entry.deletedCount++
            Unit
        }

        // The backend already holds the live grant during this short final rename/unlink.
        override fun commit(action: () -> Unit) = synchronized(lock) {
            requireActive()
            action()
            if (entry.task.type == TaskTypes.FS_DELETE) entry.deletedCount++
            entry.committed = true
        }

        override fun allowRemoteDelete(final: Boolean, claim: () -> Unit) = synchronized(lock) {
            requireActive()
            check(entry.task.type == TaskTypes.FS_DELETE && (final || entry.recursive) && entry.remoteStep == null)
            claim()
            entry.remoteStep = final
        }

        override fun confirmRemoteDelete(final: Boolean) = synchronized(lock) {
            check(entry.remoteStep == final)
            entry.remoteStep = null
            entry.deletedCount++
            if (final) entry.committed = true
        }

        override fun rejectRemoteDelete() = synchronized(lock) { entry.remoteStep = null }

        override fun remoteDeleteUnconfirmed() = synchronized(lock) { entry.remoteUnconfirmed = true }
    }

    private suspend fun coordinate(entry: Entry) {
        try {
            supervisorScope {
                val child = synchronized(lock) {
                    if (closed || !sessionJob.isActive) return@supervisorScope
                    if (entry.denial(capabilities()) != null) null else {
                        launch(start = CoroutineStart.LAZY) {
                            // Unit-returning child: a cancelled await can never orphan an Owned result.
                            try {
                                val snapshot = synchronized(lock) {
                                    if (closed || entry.revoked != null) return@launch
                                    val latest = capabilities()
                                    if (entry.denial(latest) != null) return@launch
                                    latest
                                }
                                val owned = if (entry.isMutation) {
                                    if (mutations == null) small { encoder.unsupported(entry.task.id, entry.task.type) }
                                    else mutations.execute(entry.task, snapshot, mutationPermit(entry), reservations::reserve)
                                } else backend.execute(entry.task, snapshot, reservations::reserve)
                                entry.result.set(owned)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Throwable) {
                                // The coordinator emits the fixed, false internal failure after cleanup.
                            }
                        }.also { entry.child = it }
                    }
                }
                child?.start()
                child?.join()
            }
            currentCoroutineContext().ensureActive()
            publish(entry, entry.result.getAndSet(null))
        } finally {
            entry.result.getAndSet(null)?.close()
        }
    }

    private suspend fun publish(entry: Entry, initial: OwnedMcpResult?) {
        var owned = initial
        var denialResult = false
        try {
            while (true) {
                if (owned == null) {
                    val denial = synchronized(lock) { entry.denial(capabilities()) }
                    owned = small {
                        when {
                            entry.remoteStep != null || entry.remoteUnconfirmed -> encoder.encode(entry.task.id, entry.task.type,
                                FsDeleteResult(entry.deletedCount, "commit_unconfirmed"))
                            denial != null -> mutationDenial(entry, denial)
                            entry.deletedCount > 0 -> encoder.encode(entry.task.id, entry.task.type,
                                FsDeleteResult(entry.deletedCount, "commit_unconfirmed"))
                            entry.committed -> {
                                encoder.encode(entry.task.id, entry.task.type, FsWriteResult(error = "commit_unconfirmed"))
                            }
                            else -> encoder.internalFailure(entry.task.id, entry.task.type)
                        }
                    }
                    denialResult = denial != null
                }
                val decision = synchronized(lock) {
                    if (closed || !sessionJob.isActive) Publish.Drop
                    else {
                        val denial = entry.denial(capabilities())
                        if (denial != null && !denialResult) Publish.Deny(denial)
                        else {
                            entry.published = true
                            Publish.Send
                        }
                    }
                }
                when (decision) {
                    Publish.Drop -> return
                    is Publish.Deny -> {
                        owned.close()
                        owned = small { mutationDenial(entry, decision.error) }
                        denialResult = true
                    }
                    Publish.Send -> {
                        val sending = owned
                        owned = null
                        sendOwned(sending)
                        return
                    }
                }
            }
        } finally {
            owned?.close()
        }
    }

    private fun mutationDenial(entry: Entry, denial: McpBusinessError): TaskResult =
        if (entry.remoteStep != null || entry.remoteUnconfirmed) {
            encoder.encode(entry.task.id, entry.task.type, FsDeleteResult(entry.deletedCount, "commit_unconfirmed"))
        } else if (entry.deletedCount > 0) {
            encoder.encode(entry.task.id, entry.task.type, FsDeleteResult(entry.deletedCount, denial.message))
        } else encoder.businessError(entry.task.id, entry.task.type, denial)

    private suspend fun small(encode: () -> TaskResult): OwnedMcpResult {
        val reservation = reservations.reserve(SMALL_RESULT_BYTES)
        try {
            currentCoroutineContext().ensureActive()
            val result = encode()
            check(result.serializedSize <= SMALL_RESULT_BYTES)
            currentCoroutineContext().ensureActive()
            return OwnedMcpResult(result, reservation)
        } catch (failure: Throwable) {
            reservation.close()
            throw failure
        }
    }

    private suspend fun sendOwned(owned: OwnedMcpResult) {
        var handedOff = false
        try {
            currentCoroutineContext().ensureActive()
            handedOff = true
            // From invocation onward Channel owns delivery/drop, including prompt cancellation.
            outgoing.send(owned)
        } finally {
            if (!handedOff) owned.close()
        }
    }

    /** One bounded projection per registration; producing a report never occupies the RPC sender. */
    suspend fun queryConfig(id: Long, report: () -> TaskResult) {
        val query = synchronized(lock) {
            if (closed || !sessionJob.isActive || queryActive || !capabilities().configQueryEnabled) null
            else {
                queryActive = true
                ConfigRequest(id, configEpoch)
            }
        }
        if (query == null) {
            sendOwned(small { configFailure(id) })
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = queryDenied(query) ?: try { report() }
                catch (_: Exception) { currentCoroutineContext().ensureActive(); configFailure(id) }
            queries.send(ConfigReply(query, result))
        }
    }

    private fun queryDenied(query: ConfigRequest): TaskResult? = synchronized(lock) {
        when {
            closed || !sessionJob.isActive || query.epoch != configEpoch || !capabilities().configQueryEnabled ->
                configFailure(query.id)
            System.nanoTime() - query.started >= RemoteConfigQuery.TIMEOUT_MILLIS * 1_000_000L ->
                configFailure(query.id, "Configuration query timed out")
            else -> null
        }
    }

    private fun configFailure(id: Long, message: String = "Configuration query unavailable") =
        TaskResult.newBuilder().setType(TaskTypes.REPORT_CONFIG).setId(id).setData(message).build()

    /** Direct collector handoff: no merge/buffer/channelFlow between Owned and requestTask. */
    fun outgoingWith(legacy: ReceiveChannel<TaskResult>): Flow<TaskResult> = flow {
        var legacyOpen = true
        var mcpOpen = true
        var queriesOpen = true
        while (legacyOpen || mcpOpen) {
            selectUnbiased<Unit> {
                if (queriesOpen) queries.onReceiveCatching { received ->
                    val reply = received.getOrNull()
                    if (reply == null) queriesOpen = false
                    else try { emit(queryDenied(reply.query) ?: reply.result) }
                    finally { synchronized(lock) { queryActive = false } }
                }
                if (legacyOpen) legacy.onReceiveCatching { received ->
                    if (received.isClosed) legacyOpen = false else emit(received.getOrThrow())
                }
                if (mcpOpen) outgoing.onReceiveCatching { received ->
                    if (received.isClosed) mcpOpen = false else {
                        val owned = received.getOrThrow()
                        try { emit(owned.result) } finally { owned.close() }
                    }
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        sessionJob.cancel()
        reservations.close()
        outgoing.cancel()
        queries.cancel()
    }

    internal suspend fun join() = sessionJob.join()

    private class Entry(val task: Task, val requestLease: McpLease, grants: RemoteCapabilities) {
        val directory = grants.mcpWorkDirectory
        val isMutation = task.type == TaskTypes.FS_WRITE || task.type == TaskTypes.FS_DELETE
        var recursiveGrant = grants.isEnabled(RemoteCapability.MCP_RECURSIVE_DELETE)
        var recursive = false
        var deletedCount = 0
        // null: no outstanding permission. false: a descendant. true: the final target.
        var remoteStep: Boolean? = null
        var remoteUnconfirmed = false
        var committed = false
        var revoked: McpBusinessError? = null
        var published = false
        var child: Job? = null
        val result = AtomicReference<OwnedMcpResult?>()
    }

    private sealed interface Intake {
        class Accepted(val coordinator: Job) : Intake
        class Rejected(val error: McpBusinessError) : Intake
    }

    private sealed interface Publish {
        data object Drop : Publish
        data object Send : Publish
        class Deny(val error: McpBusinessError) : Publish
    }

    private companion object {
        const val RESULT_CHANNEL_CAPACITY = 4
        const val SMALL_RESULT_BYTES = 1024L
    }
}
