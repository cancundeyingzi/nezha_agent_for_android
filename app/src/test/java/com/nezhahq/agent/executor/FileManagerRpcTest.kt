package com.nezhahq.agent.executor

import android.content.ContextWrapper
import com.google.protobuf.ByteString
import com.nezhahq.agent.SilentLoggerRule
import io.grpc.InsecureServerCredentials
import io.grpc.Status
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.okhttp.OkHttpServerBuilder
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import proto.Nezha.IOStreamData
import proto.Nezha.Task
import proto.Nezha.TaskResult
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineImplBase
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

class FileManagerRpcTest {
    @get:Rule val logger = SilentLoggerRule()

    @Test fun serverReceivesFinalErrorBeforeRequestHalfClose() = runBlocking {
        val received = CompletableDeferred<List<IOStreamData>>()
        val service = object : NezhaServiceCoroutineImplBase() {
            override fun iOStream(requests: Flow<IOStreamData>): Flow<IOStreamData> = flow {
                val header = ByteBuffer.allocate(9).put(2).putLong(UploadSession.MAX_UPLOAD_BYTES + 1).array()
                emit(IOStreamData.newBuilder().setData(ByteString.copyFrom(header)).build())
                // The server completes the RPC only after the client half-closes.
                received.complete(requests.toList())
            }
        }
        withStub(service) { stub ->
            FileManager(ContextWrapper(null), stub, "invalid").run()
            val frames = received.await()
            assertEquals(2, frames.size)
            assertTrue(frames[0].data.toStringUtf8().endsWith("invalid"))
            assertTrue(frames[1].data.toStringUtf8().startsWith("NERR"))
        }
    }

    @Test fun fileRpcDisconnectReleasesBlockedReaderWhileTaskRpcStaysActive() = runBlocking {
        val readStarted = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        val shell = object : PrivilegedFileShell by NoPrivilegedFileShell {
            override fun isAuthorized() = true
            override fun openFile(path: String): InputStream = object : InputStream() {
                override fun read(): Int {
                    readStarted.complete(Unit)
                    check(closed.await(30, TimeUnit.SECONDS)) { "Reader was not closed" }
                    throw IOException("Reader closed")
                }
                override fun close() = closed.countDown()
            }
        }
        val finishTasks = CompletableDeferred<Unit>()
        val service = object : NezhaServiceCoroutineImplBase() {
            override fun requestTask(requests: Flow<TaskResult>): Flow<Task> = flow {
                emit(Task.getDefaultInstance())
                finishTasks.await()
                emit(Task.getDefaultInstance())
            }
            override fun iOStream(requests: Flow<IOStreamData>): Flow<IOStreamData> = flow {
                val command = byteArrayOf(1) + "file".toByteArray()
                emit(IOStreamData.newBuilder().setData(ByteString.copyFrom(command)).build())
                readStarted.await()
                throw Status.UNAVAILABLE.asException()
            }
        }
        try {
            withStub(service) { stub ->
                val firstTask = CompletableDeferred<Unit>()
                val tasks = async { stub.requestTask(emptyFlow()).onEach { firstTask.complete(Unit) }.count() }
                firstTask.await()
                FileManager(ContextWrapper(null), "file", { fileManagerRpc(stub, it) }, shell).run()
                assertEquals(0L, closed.count)
                assertTrue(tasks.isActive)
                finishTasks.complete(Unit)
                assertEquals(2, tasks.await())
            }
        } finally {
            closed.countDown()
        }
    }

    private suspend fun withStub(
        service: NezhaServiceCoroutineImplBase,
        block: suspend CoroutineScope.(NezhaServiceCoroutineStub) -> Unit
    ) {
        val address = InetSocketAddress("127.0.0.1", 0)
        val server = OkHttpServerBuilder.forPort(address, InsecureServerCredentials.create())
            .addService(service).build().start()
        val channel = OkHttpChannelBuilder.forAddress(address.hostString, server.port).usePlaintext().build()
        try {
            withTimeout(10_000) { block(NezhaServiceCoroutineStub(channel)) }
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
