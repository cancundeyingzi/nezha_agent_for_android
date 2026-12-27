package com.nezhahq.agent.service

import com.nezhahq.agent.core.mcp.McpPolicy
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.task.RemoteCapabilityPolicy
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.mcp.McpSession
import com.nezhahq.agent.mcp.transfer.TransferSession
import com.nezhahq.agent.core.model.RemoteCapability
import com.nezhahq.agent.util.DashboardSessionWatchdog
import com.nezhahq.agent.util.Logger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import proto.Nezha.Task
import proto.Nezha.TaskResult

/**
 * Owns the live capability grant and current MCP registration for one runtime.
 * Each run creates one task scope: workers, legacy results and traditional sessions survive its
 * replaceable RequestTask producer. MCP work and reservations belong only to that producer.
 */
internal class TaskDispatcher(
    initialCapabilities: RemoteCapabilities,
    private val createMcpSession: (CoroutineScope, () -> RemoteCapabilities) -> McpSession,
    private val executeShortTask: suspend (Task, RemoteCapabilities) -> TaskResult,
    private val idleTimeoutMillis: Long = DashboardSessionWatchdog.TASK_IDLE_TIMEOUT_MS,
    private val liveCapabilities: LiveRemoteCapabilities? = null,
    private val reportConfig: ((Task, RemoteCapabilities) -> TaskResult)? = null
) {
    private val configuredCapabilities = AtomicReference(initialCapabilities)
    private val currentMcpSession = AtomicReference<McpSession?>()
    private val transfers = AtomicReference<TransferSession?>()

    fun capabilities(): RemoteCapabilities = liveCapabilities?.current ?: configuredCapabilities.get()

    private fun revokeTransfers(previous: RemoteCapabilities, updated: RemoteCapabilities) {
        transfers.get()?.revoke { upload ->
            previous.mcpWorkDirectory == updated.mcpWorkDirectory && updated.mcpWorkDirectory.isNotEmpty() &&
                updated.isEnabled(if (upload) RemoteCapability.MCP_WRITE else RemoteCapability.FILE_MANAGER)
        }
    }

    suspend fun updateCapabilities(updated: RemoteCapabilities) {
        revokeTransfers(configuredCapabilities.getAndSet(updated), updated)
        currentMcpSession.get()?.revokeDisabled(::capabilities)
    }

    suspend fun run(
        openStream: (Flow<TaskResult>) -> Flow<Task>,
        createTransfers: ((CoroutineScope) -> TransferSession)? = null,
        createStreamSessions: (CoroutineScope, SendChannel<TaskResult>) -> StreamSessionManager
    ): Unit = coroutineScope {
        val results = Channel<TaskResult>(TASK_RESULT_BUFFER_CAPACITY)
        val shortTasks = Channel<Task>(SHORT_TASK_QUEUE_CAPACITY)
        val commands = Channel<Task>(COMMAND_QUEUE_CAPACITY)
        val streamSessions = createStreamSessions(this, results)
        val budget = TaskByteBudget()
        fun worker(queue: Channel<Task>) = launch {
            for (task in queue) {
                val result = try {
                    executeShortTask(task, capabilities())
                } finally {
                    budget.release(task)
                }
                results.send(result)
            }
        }
        val workers = List(SHORT_TASK_WORKER_COUNT) { worker(shortTasks) } +
            List(COMMAND_WORKER_COUNT) { worker(commands) }
        var registration: McpSession? = null
        var previous = capabilities()
        val observation = liveCapabilities?.observeRevocations { updated ->
            revokeTransfers(previous, updated)
            previous = updated
            val children = currentMcpSession.get()?.markDisabled { updated }.orEmpty()
            if (children.isNotEmpty()) launch {
                children.forEach(Job::cancel)
                children.joinAll()
            }
        }
        try {
            consumeWithIdleRestart(
                idleTimeoutMillis = idleTimeoutMillis,
                streamName = "RequestTask stream",
                onStreamStarted = { streamScope ->
                    transfers.set(createTransfers?.invoke(streamScope))
                    createMcpSession(streamScope, ::capabilities).also {
                        registration = it
                        currentMcpSession.set(it)
                    }
                },
                openStream = {
                    // This producer and its outgoing flow capture the same registration. Neither
                    // routes late work through the mutable pointer used for capability updates.
                    val mcp = checkNotNull(registration)
                    openStream(mcp.outgoingWith(results))
                        .buffer(TASK_INPUT_BUFFER_CAPACITY)
                        .produceIn(this)
                },
                onStreamStopped = {
                    transfers.getAndSet(null)?.close()
                    registration?.let { stopped ->
                        currentMcpSession.compareAndSet(stopped, null)
                        stopped.close()
                    }
                    registration = null
                },
                onIdleRestart = { Logger.i("AgentRuntime: 任务流空闲，仅重建任务流") }
            ) { task ->
                route(task, shortTasks, commands, results, budget, streamSessions, checkNotNull(registration))
            }
        } finally {
            observation?.close()
            workers.forEach(Job::cancel)
            shortTasks.close()
            commands.close()
            results.close()
        }
    }

    private suspend fun route(
        task: Task,
        shortTasks: SendChannel<Task>,
        commands: SendChannel<Task>,
        results: SendChannel<TaskResult>,
        budget: TaskByteBudget,
        streamSessions: StreamSessionManager,
        mcp: McpSession
    ) {
        if (task.type == TaskTypes.FS_TRANSFER) {
            val transfer = transfers.get()
            if (transfer != null) transfer.handle(task.data)
            else results.send(buildFailedTaskResult(task, "File transfer unavailable"))
            return
        }
        if (task.type == TaskTypes.REPORT_CONFIG) {
            // Avoid retaining an arbitrary payload in the pending query.
            val header = Task.newBuilder().setId(task.id).setType(task.type).build()
            mcp.queryConfig(header.id) {
                reportConfig?.invoke(header, capabilities()) ?: buildFailedTaskResult(header, "Configuration query unavailable")
            }
            return
        }
        if (McpPolicy.family(task.type) != null) {
            mcp.handle(task)
            return
        }
        RemoteCapabilityPolicy.denialReason(task.type, capabilities())?.let { reason ->
            results.send(buildFailedTaskResult(task, reason))
            return
        }
        if (task.type in TaskTypes.STREAM_TASKS) {
            streamSessions.launch(task)
        } else if (task.type == TaskTypes.COMMAND) {
            enqueueShortTaskWithBackpressure(task, commands, results, budget, queueName = "command")
        } else {
            enqueueShortTaskWithBackpressure(task, shortTasks, results, budget)
        }
    }

    private companion object {
        const val SHORT_TASK_WORKER_COUNT = 8
        const val SHORT_TASK_QUEUE_CAPACITY = 64
        const val COMMAND_WORKER_COUNT = 2
        const val COMMAND_QUEUE_CAPACITY = 16
        const val TASK_INPUT_BUFFER_CAPACITY = 0
        const val TASK_RESULT_BUFFER_CAPACITY = 8
    }
}
