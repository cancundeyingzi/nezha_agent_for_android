package com.nezhahq.agent.mcp.transfer

import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.workspace.R2WorkspaceAccess
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import io.grpc.InsecureServerCredentials
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.okhttp.OkHttpServerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import proto.Nezha.IOStreamData
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineImplBase
import proto.NezhaServiceGrpcKt.NezhaServiceCoroutineStub

class TransferProtocolTest {
    @Test fun acceptsGoOmittedZeroSizeAndUsesStrictJsonTypes() {
        fun parse(fields: String) = parseTransfer("""{"stream_id":"关联","op":"upload","path":"/work/file"$fields}""")
        assertEquals(0L, parse("")!!.request!!.size)
        assertEquals(MAX_TRANSFER_BYTES, parse(""","size":104857600""")!!.request!!.size)
        assertEquals(416, parse(""","mode":"0640"""")!!.request!!.mode)
        for (bad in listOf(""","size":-1""", ""","size":1e2""", ""","size":"1"""", ""","size":104857601""",
            ""","size":1,"size":2""", ""","create_dirs":1""", ""","mode":"4777"""", ""","expected_sha256":"bad"""")) {
            val result = parse(bad)!!
            assertEquals("关联", result.id)
            assertNull(result.request)
        }
        assertNotNull(parse(""","future":{"nested":[1,{}]}""")!!.request)
        assertNull(parse(""","future":TRUE"""))
        assertNull(parse(""","stream_id":"other""""))
        assertNull(parseTransfer("""{"stream_id":"valid","op":"download"} trailing"""))
    }

    @Test fun goldenFramesMatchOfficialNetworkByteOrder() {
        val hash = ByteArray(32) { (31 - it).toByte() }
        val size = 0x0102030405060708L
        val sizeBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertArrayEquals(byteArrayOf(-1, 5, -1, 5) + "中".toByteArray(), TransferFrames.hello("中").toByteArray())
        assertArrayEquals("NZTU".toByteArray() + sizeBytes, TransferFrames.upload(size).toByteArray())
        assertArrayEquals("NZTD".toByteArray() + sizeBytes + ByteArray(32), TransferFrames.download(size).toByteArray())
        assertArrayEquals("NZTO".toByteArray() + sizeBytes + hash, TransferFrames.success(size, hash).toByteArray())
        assertArrayEquals("NZTC".toByteArray() + byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1, 7),
            TransferFrames.chunk(byteArrayOf(7, 8), 1).toByteArray())
        assertEquals("NZTEpermission_denied", TransferFrames.error("permission_denied").toStringUtf8())
    }

    @Test fun uploadTreatsMagicAsDataAndRejectsOverflowBeforeWriting() = runBlocking {
        val payload = ByteString.copyFromUtf8("NZTE")
        val frames = listOf(ByteString.EMPTY, payload).iterator()
        val written = ByteArrayOutputStream()
        var progressCount = 0
        receiveUpload(4, { frames.next() }, written::write) { progressCount++ }
        assertEquals(1, progressCount)
        assertArrayEquals(payload.toByteArray(), written.toByteArray())
        for ((size, frame, category) in listOf(Triple(3L, payload, "upload_oversend"), Triple(1L, null, "unexpected_eof"))) {
            val thrown = runCatching { receiveUpload(size, { frame }, { error("unexpected write") }, {}) }.exceptionOrNull()
            assertEquals(category, (thrown as TransferFailure).category)
        }
    }

    @Test fun downloadChecksEofOnSameSourceAndHashesActualChunkBytes() = runBlocking {
        for (n in listOf(0, 1, TransferFrames.CHUNK_BYTES - 1, TransferFrames.CHUNK_BYTES, TransferFrames.CHUNK_BYTES + 1)) {
            val data = ByteArray(n) { it.toByte() }
            val input = ByteArrayInputStream(data)
            val frames = mutableListOf<ByteString>()
            val digest = sendDownload(n.toLong(), input::read, { frames.add(it) }, {})
            assertEquals(TransferFrames.download(n.toLong()), frames.first())
            val bytes = ByteArrayOutputStream()
            frames.drop(1).forEach { frame ->
                assertTrue(frame.size() <= TransferFrames.MAX_FRAME)
                assertEquals("NZTC", frame.substring(0, 4).toStringUtf8())
                assertEquals(frame.size() - 12L, ByteBuffer.wrap(frame.substring(4, 12).toByteArray()).long)
                frame.substring(12).writeTo(bytes)
            }
            assertArrayEquals(data, bytes.toByteArray())
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(data), digest)
        }
        for (advertised in listOf(0L, 2L)) {
            val file = ByteArrayInputStream(byteArrayOf(1))
            val thrown = runCatching { sendDownload(advertised, file::read, {}, {}) }.exceptionOrNull()
            assertEquals("source_changed", (thrown as TransferFailure).category)
        }
    }

    @Test fun hundredMiBFlowsThroughFixedBuffersInBothDirections() = runBlocking {
        val block = ByteString.copyFrom(ByteArray(TransferFrames.MAX_FRAME))
        var uploaded = 0L
        receiveUpload(MAX_TRANSFER_BYTES, { block }, { uploaded += it.size }, {})
        assertEquals(MAX_TRANSFER_BYTES, uploaded)
        var remaining = MAX_TRANSFER_BYTES
        var transmitted = 0L
        sendDownload(MAX_TRANSFER_BYTES, { buffer ->
            if (remaining == 0L) -1 else minOf(buffer.size.toLong(), remaining).toInt().also { remaining -= it }
        }, { frame ->
            if (frame.substring(0, 4).toStringUtf8() == "NZTC") transmitted += frame.size() - 12
        }, {})
        assertEquals(MAX_TRANSFER_BYTES, transmitted)
    }

    @Test fun deniedRpcReceivesHelloThenErrorBeforeHalfClose() = runBlocking {
        val received = CompletableDeferred<List<ByteString>>()
        val service = object : NezhaServiceCoroutineImplBase() {
            override fun iOStream(requests: Flow<IOStreamData>): Flow<IOStreamData> = flow {
                val frames = mutableListOf<ByteString>()
                requests.collect { frames.add(it.data) }
                received.complete(frames)
            }
        }
        val address = InetSocketAddress("127.0.0.1", 0)
        val server = OkHttpServerBuilder.forPort(address, InsecureServerCredentials.create()).addService(service).build().start()
        val channel = OkHttpChannelBuilder.forAddress(address.hostString, server.port).usePlaintext().build()
        val stub = NezhaServiceCoroutineStub(channel)
        val session = TransferSession(this, { stub.iOStream(it) }, { null })
        try {
            session.handle("""{"stream_id":"s","op":"download","path":"/work/f"}""")
            assertEquals(listOf(TransferFrames.hello("s"), TransferFrames.error("permission_denied")),
                withTimeout(5_000) { received.await() })
        } finally {
            session.close()
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test fun busyUsesIndependentErrorSlotAndRevocationSurvivesImmediateRegrant() = runBlocking {
        val active = CountDownLatch(2)
        val release = CountDownLatch(1)
        val received = Channel<Pair<String, String>>(Channel.UNLIMITED)
        val access = R2WorkspaceAccess(WorkspaceFiles(File("/unused")), {
            active.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            error("backend reached its next stage")
        }, { error("must not commit") })
        val session = TransferSession(this, { requests ->
            flow {
                val frames = mutableListOf<ByteString>()
                requests.collect { frames.add(it.data) }
                received.send(frames.first().substring(4).toStringUtf8() to frames.last().toStringUtf8())
            }
        }, { access })
        fun submit(id: String) = session.handle("""{"stream_id":"$id","op":"upload","path":"/unused/f","size":1}""")
        try {
            submit("a")
            submit("b")
            assertTrue(active.await(5, TimeUnit.SECONDS))
            submit("third")
            assertEquals("third" to "NZTEbusy", withTimeout(5_000) { received.receive() })
            session.revoke { false }
            session.revoke { true }
            release.countDown()
            val ended = withTimeout(5_000) { listOf(received.receive(), received.receive()).toMap() }
            assertEquals(mapOf("a" to "NZTEpermission_denied", "b" to "NZTEpermission_denied"), ended)
        } finally {
            release.countDown()
            session.close()
        }
    }

    @Test fun scopedDownloadBackendsReceiveOnlyTheBoundWorkspaceAndCannotSendAfterRevocation() = runBlocking {
        val granted = R2WorkspaceAccess(WorkspaceFiles(File("/bound")), {}, { error("read only") })
        val entered = CompletableDeferred<Unit>()
        val output = CompletableDeferred<List<ByteString>>()
        val checks = AtomicInteger()
        val session = TransferSession(this, { requests ->
            flow {
                val sent = mutableListOf<ByteString>()
                requests.collect { sent += it.data }
                output.complete(sent)
            }
        }, { upload -> if (upload) null else granted }, privilegedDownload = { request, files, send, check, _, _ ->
            assertFalse(request.upload)
            assertTrue(files === granted.files)
            check()
            checks.incrementAndGet()
            send(TransferFrames.download(1)) { }
            entered.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        })
        try {
            session.handle("""{"stream_id":"helper","op":"download","path":"/bound/f"}""")
            withTimeout(5_000) { entered.await() }
            session.revoke { false }
            val frames = withTimeout(5_000) { output.await() }
            assertEquals(1, checks.get())
            assertEquals(listOf(TransferFrames.hello("helper"), TransferFrames.download(1),
                TransferFrames.error("permission_denied")), frames)
        } finally { session.close() }
    }

    @Test fun finalPrivilegedCredentialIsRecheckedAtEmitAndReleasedOnDenial() = runBlocking {
        val access = R2WorkspaceAccess(WorkspaceFiles(File("/bound")), {}, { error("read only") })
        val sent = CompletableDeferred<List<ByteString>>()
        val released = CompletableDeferred<Unit>()
        val session = TransferSession(this, { requests ->
            flow {
                val frames = mutableListOf<ByteString>()
                requests.collect { frames += it.data }
                sent.complete(frames)
            }
        }, { access }, privilegedDownload = { _, _, send, _, _, retain ->
            send(TransferFrames.download(0)) { }
            retain({ throw SecurityException() }, AutoCloseable { released.complete(Unit) })
            TransferFrames.success(0, ByteArray(32))
        })
        try {
            session.handle("""{"stream_id":"f","op":"download","path":"/bound/f"}""")
            assertEquals(listOf(TransferFrames.hello("f"), TransferFrames.download(0), TransferFrames.error("permission_denied")),
                withTimeout(5_000) { sent.await() })
            withTimeout(5_000) { released.await() }
        } finally { session.close() }
    }
}
