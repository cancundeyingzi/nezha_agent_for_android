package com.nezhahq.agent.grpc

import com.nezhahq.agent.core.task.TaskTypes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import proto.Nezha.Task
import proto.Nezha.TaskResult
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

/** Some proxies wait for the first request DATA before forwarding a bidirectional RPC.
 * The dashboard cannot send its first task until it sees that RPC. Send one id-zero
 * keepalive per registration, before taking ownership of any queued result.
 */
internal fun NezhaServiceCoroutineStub.openTaskStream(results: Flow<TaskResult>): Flow<Task> =
    requestTask(results.onStart {
        emit(TaskResult.newBuilder().setType(TaskTypes.KEEPALIVE).setSuccessful(true).build())
    })
