package com.nezhahq.agent.executor

import com.google.protobuf.ByteString
import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.util.TcpConnector
import io.grpc.InsecureServerCredentials
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.okhttp.OkHttpServerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import proto.Nezha.IOStreamData
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineImplBase
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

class NatManagerTest {
    @get:Rule val logger = SilentLoggerRule()

    @Test fun localEofDrainsQueuedBytesAndAcceptsFinalRemoteBytes() = runBlocking {
        val payload = ByteArray(46_079) { it.toByte() }
        val reply = ByteArray(12_345) { (it + 1).toByte() }
        val received = CompletableDeferred<List<IOStreamData>>()
        val service = object : NezhaServiceCoroutineImplBase() {
            override fun iOStream(requests: Flow<IOStreamData>): Flow<IOStreamData> = flow {
                // Only respond once the client has half-closed.
                received.complete(requests.toList())
                emit(IOStreamData.newBuilder().setData(ByteString.copyFrom(reply)).build())
            }
        }
        val output = runSession(service, payload, 5_000)
        assertTrue("missing request half-close", received.isCompleted)
        val frames = received.await()
        assertArrayEquals(
            byteArrayOf(-1, 5, -1, 5) + "test".toByteArray(),
            frames.first().data.toByteArray()
        )
        val bytes = ByteArrayOutputStream()
        frames.drop(1).forEach { it.data.writeTo(bytes) }
        assertArrayEquals(payload, bytes.toByteArray())
        assertArrayEquals(reply, output)
    }

    @Test fun peerThatIgnoresHalfCloseCannotKeepTheSessionAlive() = runBlocking {
        val halfClosed = CompletableDeferred<Unit>()
        val service = object : NezhaServiceCoroutineImplBase() {
            override fun iOStream(requests: Flow<IOStreamData>): Flow<IOStreamData> = flow {
                requests.toList()
                halfClosed.complete(Unit)
                awaitCancellation()
            }
        }
        runSession(service, byteArrayOf(), 2_000)
        assertTrue("missing request half-close", halfClosed.isCompleted)
    }

    @Test fun stalledLocalWriteClosesTheSocketEvenWhileTheRpcIsOpen() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        val socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) = Unit
            override fun getInputStream() = object : java.io.InputStream() {
                override fun read(): Int { closed.await(8, TimeUnit.SECONDS); return -1 }
            }
            override fun getOutputStream() = object : OutputStream() {
                override fun write(value: Int) {
                    started.complete(Unit)
                    closed.await(8, TimeUnit.SECONDS)
                    throw IOException("socket closed")
                }
            }
            override fun close() {
                super.close()
                closed.countDown()
            }
        }
        val service = object : NezhaServiceCoroutineImplBase() {
            override fun iOStream(requests: Flow<IOStreamData>): Flow<IOStreamData> = flow {
                requests.first()
                emit(IOStreamData.newBuilder().setData(ByteString.copyFromUtf8("x")).build())
                awaitCancellation()
            }
        }
        withTimeout(5_000) { runSession(service, byteArrayOf(), 10_000, socket, 300) }
        assertTrue(started.isCompleted)
        assertTrue(socket.isClosed)
    }

    private suspend fun runSession(
        service: NezhaServiceCoroutineImplBase,
        payload: ByteArray,
        drainTimeoutMillis: Long,
        providedSocket: Socket? = null,
        writeTimeoutMillis: Long = 60_000
    ): ByteArray {
        val output = ByteArrayOutputStream()
        val socket = providedSocket ?: object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) = Unit
            override fun getInputStream() = ByteArrayInputStream(payload)
            override fun getOutputStream() = output
        }
        val address = InetSocketAddress("127.0.0.1", 0)
        val server = OkHttpServerBuilder.forPort(address, InsecureServerCredentials.create())
            .addService(service).build().start()
        val channel = OkHttpChannelBuilder.forAddress(address.hostString, server.port).usePlaintext().build()
        try {
            val connector = TcpConnector(createSocket = { socket })
            val manager = NatManager(
                NezhaServiceCoroutineStub(channel), "test", "127.0.0.1:443", connector, drainTimeoutMillis, writeTimeoutMillis
            )
            withTimeout(10_000) { manager.run() }
            assertTrue(socket.isClosed)
            return output.toByteArray()
        } finally {
            socket.close()
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
