package com.nezhahq.agent.service

import com.nezhahq.agent.core.task.TaskTypes
import kotlinx.coroutines.channels.SendChannel
import proto.Nezha.Task
import proto.Nezha.TaskResult

internal enum class ShortTaskAdmission {
    ENQUEUED,
    REJECTED_QUEUE_FULL
}

/** Keep the two queues independent even when large commands fill their entire byte allowance. */
internal class TaskByteBudget(private val limitPerQueue: Int = 4 * 1024 * 1024) {
    private var commands = 0
    private var probes = 0

    @Synchronized
    fun reserve(task: Task): Boolean {
        val bytes = task.serializedSize
        val command = task.type == TaskTypes.COMMAND
        val used = if (command) commands else probes
        if (bytes > limitPerQueue - used) return false
        if (command) commands += bytes else probes += bytes
        return true
    }

    @Synchronized
    fun release(task: Task) {
        if (task.type == TaskTypes.COMMAND) commands -= task.serializedSize else probes -= task.serializedSize
        check(commands >= 0 && probes >= 0)
    }
}

/**
 * Enqueues one short task without creating an unbounded collection of suspended senders.
 *
 * When the worker queue is full, the caller itself applies backpressure while reporting the
 * rejection. This keeps memory bounded and lets gRPC flow control slow the Dashboard down.
 */
internal suspend fun enqueueShortTaskWithBackpressure(
    task: Task,
    shortTaskQueue: SendChannel<Task>,
    resultChannel: SendChannel<TaskResult>,
    budget: TaskByteBudget,
    queueName: String = "short-task"
): ShortTaskAdmission {
    if (budget.reserve(task)) {
        val admission = shortTaskQueue.trySend(task)
        if (admission.isSuccess) return ShortTaskAdmission.ENQUEUED
        budget.release(task)
        if (admission.isClosed) admission.getOrThrow()
    }

    resultChannel.send(
        buildFailedTaskResult(
            task,
            "Task dropped: local $queueName queue is full."
        )
    )
    return ShortTaskAdmission.REJECTED_QUEUE_FULL
}

internal fun buildFailedTaskResult(task: Task, message: String): TaskResult =
    TaskResult.newBuilder()
        .setId(task.id)
        .setType(task.type)
        .setSuccessful(false)
        .setData(message)
        .build()
