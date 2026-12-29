package com.nezhahq.agent.grpc

import com.nezhahq.agent.core.task.TaskTypes
import io.grpc.InsecureServerCredentials
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.okhttp.OkHttpServerBuilder
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import proto.Nezha.Task
import proto.Nezha.TaskResult
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineImplBase
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

class TaskStreamTest {
    @Test fun eachRegistrationUnblocksADataGatedPeerBeforeAnyResultExists() = runBlocking {
        val frames = Channel<List<TaskResult>>(Channel.UNLIMITED)
        val service = object : NezhaServiceCoroutineImplBase() {
            override fun requestTask(requests: Flow<TaskResult>): Flow<Task> = flow {
                val received = mutableListOf<TaskResult>()
                requests.collect { result ->
                    received += result
                    // Simulate a proxy that only forwards the RPC after receiving DATA.
                    if (received.size == 1) {
                        emit(Task.newBuilder().setType(TaskTypes.KEEPALIVE).setId(42).build())
                    }
                }
                frames.send(received)
            }
        }
        val address = InetSocketAddress("127.0.0.1", 0)
        val server = OkHttpServerBuilder.forPort(address, InsecureServerCredentials.create())
            .addService(service).build().start()
        val channel = OkHttpChannelBuilder.forAddress(address.hostString, server.port).usePlaintext().build()
        try {
            val stub = NezhaServiceCoroutineStub(channel)
            val initial = TaskResult.newBuilder().setType(TaskTypes.KEEPALIVE).setSuccessful(true).build()
            withTimeout(10_000) {
                repeat(2) {
                    val replies = Channel<TaskResult>(1)
                    stub.openTaskStream(replies.receiveAsFlow()).collect { task ->
                        assertEquals(42L, task.id)
                        replies.send(initial.toBuilder().setId(task.id).build())
                        replies.close()
                    }
                    assertEquals(listOf(initial, initial.toBuilder().setId(42).build()), frames.receive())
                }
            }
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
