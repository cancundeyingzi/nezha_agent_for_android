package com.nezhahq.agent.device

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.protobuf.ByteString
import com.nezhahq.agent.core.model.AgentConfig
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.grpc.GrpcConnection
import com.nezhahq.agent.grpc.GrpcTransportMode
import com.nezhahq.agent.service.AgentRuntime
import com.nezhahq.agent.service.AgentRuntimeController
import com.nezhahq.agent.service.AgentRuntimeFactory
import com.nezhahq.agent.service.RuntimeKeepAliveFactory
import com.nezhahq.agent.service.RuntimeNetworkRegistrar
import com.nezhahq.agent.service.RuntimeNetworkRegistration
import com.nezhahq.agent.service.cleanupStaleUploads
import com.nezhahq.agent.service.keepalive.KeepAliveController
import com.nezhahq.agent.service.keepalive.KeepAliveResource
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import proto.Nezha
import proto.NezhaServiceGrpc
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

@RunWith(AndroidJUnit4::class)
class RuntimeUploadStartupRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun hostHandshakeDeliversReceiptWhenHalfClosePrecedesDemand() {
        val connection = UploadConnection(File("unused"), byteArrayOf())
        val call = connection.stub.channel.newCall(
            NezhaServiceGrpc.getReportSystemInfo2Method(), CallOptions.DEFAULT
        )
        val events = mutableListOf<String>()
        call.start(object : ClientCall.Listener<Nezha.Uint64Receipt>() {
            override fun onMessage(message: Nezha.Uint64Receipt) { events.add("receipt") }
            override fun onClose(status: Status, trailers: Metadata) { events.add(status.code.name) }
        }, Metadata())
        call.sendMessage(Nezha.Host.getDefaultInstance())
        call.halfClose()
        assertTrue(events.isEmpty())
        call.request(1)
        assertEquals(listOf("receipt", "OK"), events)
    }

    @Test fun cleanupFinishesBeforeConnectionAndImmediateRealUploadSurvives() = runBlocking {
        val directory = testDirectory()
        val cache = File(directory, "cache").apply { check(mkdir()) }
        val target = File(directory, "target.bin").apply { writeText("original") }
        val stale = File(cache, "nezha_upload_previous.tmp").apply { writeText("old partial") }
        val payload = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
        val connection = UploadConnection(target, payload)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val registrations = AtomicInteger()
        val runtime = runtime(cacheContext(cache), connection, registrations) {
            entered.complete(Unit)
            release.await()
            cleanupStaleUploads(it)
        }
        val starting = launch(Dispatchers.IO) { runtime.start() }
        try {
            withTimeout(10_000) { entered.await() }
            assertEquals(0, connection.connects.get())
            assertEquals(0, connection.taskStreams.get())
            assertEquals(0, registrations.get())
            assertTrue(stale.exists())

            release.complete(Unit)
            withTimeout(15_000) { starting.join(); connection.uploadStarted.await() }
            awaitCondition("new upload cache contains its first chunk") {
                cache.listFiles().orEmpty().any { it.length() == 4L }
            }
            assertFalse(stale.exists())
            val fresh = cache.listFiles().orEmpty().single()
            assertTrue(fresh.name.startsWith("nezha_upload_"))
            assertArrayEquals(payload.copyOfRange(0, 4), fresh.readBytes())
            assertEquals("original", target.readText())
            assertEquals(1, connection.connects.get())
            assertEquals(1, connection.taskStreams.get())
            assertEquals(1, registrations.get())

            connection.finishUpload()
            withTimeout(10_000) { connection.uploadComplete.await() }
            assertArrayEquals(payload, target.readBytes())
            awaitCondition("completed upload releases its cache") { cache.listFiles().orEmpty().isEmpty() }
            assertFalse(fresh.exists())
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        } finally {
            starting.cancelAndJoin()
            withTimeout(10_000) { runtime.stop() }
            assertTrue(directory.deleteRecursively())
        }
    }

    @Test fun cancellingControllerDuringCleanupNeverStartsConnectionOrTaskIntake() = runBlocking {
        val directory = testDirectory()
        val cache = File(directory, "cache").apply { check(mkdir()) }
        val stale = File(cache, "nezha_upload_previous.tmp").apply { writeText("old partial") }
        val connection = UploadConnection(File(directory, "target.bin"), byteArrayOf(1, 2))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val registrations = AtomicInteger()
        val runtime = runtime(cacheContext(cache), connection, registrations) {
            entered.complete(Unit)
            try { release.await(); cleanupStaleUploads(it) }
            finally { cancelled.complete(Unit) }
        }
        val controller = AgentRuntimeController(AgentRuntimeFactory { runtime })
        val starting = launch(Dispatchers.IO) { controller.reload(config()) }
        try {
            withTimeout(10_000) { entered.await(); starting.cancelAndJoin(); cancelled.await() }
            release.complete(Unit)
            assertTrue(starting.isCancelled)
            assertFalse(controller.isRunning)
            assertEquals(0, connection.connects.get())
            assertEquals(0, connection.taskStreams.get())
            assertEquals(0, registrations.get())
            assertEquals(1, connection.closes.get())
            assertEquals("old partial", stale.readText())
        } finally {
            starting.cancelAndJoin()
            withTimeout(10_000) { controller.stop() }
            assertTrue(directory.deleteRecursively())
        }
    }

    private fun runtime(
        context: Context,
        connection: UploadConnection,
        registrations: AtomicInteger,
        prepareUploads: suspend (File) -> Unit
    ): AgentRuntime {
        val noKeepAlive = object : KeepAliveResource {
            override suspend fun setEnabled(enabled: Boolean) = Unit
            override suspend fun close() = Unit
        }
        return AgentRuntime(context, config(), mainDispatcher = Dispatchers.IO,
            statusSink = { _, _ -> }, grpcConnection = connection,
            networkRegistrar = RuntimeNetworkRegistrar {
                registrations.incrementAndGet()
                RuntimeNetworkRegistration {}
            }, keepAliveFactory = RuntimeKeepAliveFactory { _, _ ->
                KeepAliveController(noKeepAlive, noKeepAlive, noKeepAlive, noKeepAlive)
            }, fetchGeoIp = { null }, prepareUploads = prepareUploads)
    }

    private fun config() = AgentConfig("127.0.0.1", 12345, "synthetic", "upload-startup", false, false,
        remoteCapabilities = RemoteCapabilities(fileManagerEnabled = true))

    private fun testDirectory() = File(deviceApplication.cacheDir, "upload-startup-${UUID.randomUUID()}")
        .apply { check(mkdir()) }

    private fun cacheContext(cache: File) = object : ContextWrapper(deviceApplication) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir() = cache
    }

    /** The real task dispatcher opens the real FileManager through these scripted Dashboard RPCs. */
    private class UploadConnection(target: File, payload: ByteArray) : GrpcConnection {
        val connects = AtomicInteger()
        val closes = AtomicInteger()
        val taskStreams = AtomicInteger()
        val uploadStarted = CompletableDeferred<Unit>()
        val uploadComplete = CompletableDeferred<Unit>()
        lateinit var finishUpload: () -> Unit
        override val transportMode = GrpcTransportMode.PLAINTEXT
        override val stub = NezhaServiceCoroutineStub(object : Channel() {
            override fun authority() = "synthetic-dashboard"
            override fun <ReqT : Any?, RespT : Any?> newCall(
                methodDescriptor: MethodDescriptor<ReqT, RespT>, callOptions: CallOptions
            ): ClientCall<ReqT, RespT> = object : ClientCall<ReqT, RespT>() {
                private lateinit var listener: Listener<RespT>
                private val method = methodDescriptor.fullMethodName.substringAfterLast('/')
                private var done = false
                private var sent = false
                private var demand = 0
                private val pending = ArrayDeque<Any>()
                override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                    listener = responseListener
                    if (method == "RequestTask") taskStreams.incrementAndGet()
                    listener.onReady()
                }
                override fun isReady() = true
                @Synchronized override fun request(numMessages: Int) {
                    demand += numMessages
                    if (method == "RequestTask" && !sent) {
                        sent = true
                        pending.add(Nezha.Task.newBuilder().setId(1).setType(TaskTypes.FILE_MANAGER)
                            .setData("{\"StreamID\":\"startup-upload\"}").build())
                    }
                    drain()
                }
                @Synchronized override fun sendMessage(value: ReqT) {
                    if (method == "IOStream") {
                        val bytes = (value as Nezha.IOStreamData).data.toByteArray()
                        if (!sent) {
                            sent = true
                            finishUpload = { enqueue(frame(payload.copyOfRange(4.coerceAtMost(payload.size), payload.size))) }
                            pending.add(frame(byteArrayOf(2) + ByteBuffer.allocate(8).putLong(payload.size.toLong()).array() +
                                target.absolutePath.toByteArray(Charsets.UTF_8)))
                            pending.add(frame(payload.copyOfRange(0, 4.coerceAtMost(payload.size))))
                            uploadStarted.complete(Unit)
                            drain()
                        } else if (bytes.contentEquals("NZUP".toByteArray())) {
                            uploadComplete.complete(Unit)
                        }
                    } else if (method == "ReportSystemState") {
                        pending.add(Nezha.Receipt.getDefaultInstance())
                        drain()
                    }
                }
                @Synchronized private fun enqueue(value: Any) { pending.add(value); drain() }
                @Suppress("UNCHECKED_CAST")
                private fun drain() {
                    while (!done && demand > 0 && pending.isNotEmpty()) {
                        demand--
                        listener.onMessage(pending.removeFirst() as RespT)
                        // grpc-kotlin's sender may half-close before the receiver calls request(1).
                        if (method == "ReportSystemInfo2") finish(Status.OK)
                    }
                }
                @Synchronized override fun halfClose() {
                    if (method == "ReportSystemInfo2") {
                        pending.add(Nezha.Uint64Receipt.getDefaultInstance())
                        drain()
                    }
                }
                @Synchronized override fun cancel(message: String?, cause: Throwable?) = finish(Status.CANCELLED)
                private fun finish(status: Status) {
                    if (!done) { done = true; listener.onClose(status, Metadata()) }
                }
            }
        })
        override fun connect() { connects.incrementAndGet() }
        override fun disconnect(preserveConnectionState: Boolean) = Unit
        override fun close() { closes.incrementAndGet() }
        private fun frame(bytes: ByteArray) = Nezha.IOStreamData.newBuilder()
            .setData(ByteString.copyFrom(bytes)).build()
    }
}
