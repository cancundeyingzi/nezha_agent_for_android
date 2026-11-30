package com.nezhahq.agent.executor

import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.util.ShellCommandResult
import android.content.ContextWrapper
import com.google.protobuf.ByteString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import proto.Nezha
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FileManagerProtocolTest {

    @get:Rule
    val silentLogger = SilentLoggerRule()

    @Test
    fun `second header follows all bytes declared by first header`() = runBlocking {
        val firstBytes = ByteArray(BUFFER_SIZE + 17) { (it % 251).toByte() }
        val secondBytes = byteArrayOf(9, 8, 7, 6)
        val source = RecordingDownloadSource(
            mapOf("first" to firstBytes, "second" to secondBytes)
        )
        val output = Collections.synchronizedList(mutableListOf<ByteArray>())
        val manager = FileManager(
            context = ContextWrapper(null),
            streamId = "test-stream",
            openIoStream = successfulSession(
                requests = listOf(downloadRequest("first"), downloadRequest("second")),
                expectedOutputFrames = 6,
                output = output
            ),
            downloads = source
        )

        withTimeout(TEST_TIMEOUT_MS) { manager.run() }

        val protocolFrames = output.drop(1)
        assertDownload(protocolFrames, 0, firstBytes).also { secondHeaderIndex ->
            assertDownload(protocolFrames, secondHeaderIndex, secondBytes)
        }
        assertEquals(listOf("first", "second"), source.openedPaths)
        assertTrue(source.openedStreams.all { it.closed })
    }

    @Test
    fun `legacy sessions fill short reads and leave the last binary chunk untouched`() = runBlocking {
        val content = ByteArray(BUFFER_SIZE + 7) { it.toByte() }
        "NERR".toByteArray().copyInto(content)
        "NZDC".toByteArray().copyInto(content, BUFFER_SIZE)
        for (hello in listOf(null, 0, 1)) {
            val requests = mutableListOf<ByteArray>()
            if (hello != null) requests += byteArrayOf(3, hello.toByte())
            requests += pathRequest(1, "empty")
            requests += pathRequest(1, "binary")
            val frames = exchange(requests, 4 + (if (hello == null) 0 else 1), files(content))
            val offset = if (hello == null) 0 else 1
            if (hello != null) assertArrayEquals("NZHI".toByteArray() + 1.toByte(), frames.first())
            assertEquals("NERR", identifier(frames[offset]))
            assertSizeFrame(frames[offset + 1], "NZTD", content.size)
            assertArrayEquals(content.copyOfRange(0, BUFFER_SIZE), frames[offset + 2])
            assertArrayEquals(content.copyOfRange(BUFFER_SIZE, content.size), frames[offset + 3])
        }
    }

    @Test
    fun `framed sessions negotiate the maximum version and delimit binary and empty downloads`() = runBlocking {
        val contentBytes = BUFFER_SIZE - 4
        val body = ByteArray(contentBytes + 4) { it.toByte() }
        "NERR".toByteArray().copyInto(body)
        "NZDE".toByteArray().copyInto(body, contentBytes)
        val frames = exchange(listOf(
            byteArrayOf(3), byteArrayOf(3, 0xff.toByte(), 0), pathRequest(1, "binary"),
            byteArrayOf(3, 1), pathRequest(1, "empty"), byteArrayOf(3, 2)
        ), 10, files(body))
        assertEquals("NERR", identifier(frames[0]))
        assertArrayEquals("NZHI".toByteArray() + 2.toByte(), frames[1])
        assertSizeFrame(frames[2], "NZTD", body.size)
        assertArrayEquals("NZDC".toByteArray() + body.copyOfRange(0, contentBytes), frames[3])
        assertArrayEquals("NZDCNZDE".toByteArray(), frames[4])
        assertSizeFrame(frames[5], "NZDE", body.size)
        assertArrayEquals("NZHI".toByteArray() + 1.toByte(), frames[6])
        assertSizeFrame(frames[7], "NZTD", 0)
        assertSizeFrame(frames[8], "NZDE", 0)
        assertArrayEquals(frames[1], frames[9])
    }

    @Test
    fun `framed failures withhold completion and permit the next download`() = runBlocking {
        for ((declared, bytes, failedExit) in listOf(
            Triple(4, "abc", false), Triple(2, "abc", false), Triple(3, "abc", true),
            Triple(0, "x", false), Triple(0, "", true)
        )) {
            val failedStream = ByteArrayInputStream(bytes.toByteArray())
            val source = object : DownloadFileSource {
                override suspend fun open(path: String) =
                    if (path == "bad") OpenedDownload(failedStream) { declared.toLong() }
                    else OpenedDownload(ByteArrayInputStream(byteArrayOf(0))) { 1L }
                override suspend fun verifyComplete(input: InputStream) {
                    if (input === failedStream && failedExit) throw IOException("reader exit 1")
                }
            }
            val expected = if (declared == 0) 5 else 6
            val frames = exchange(listOf(byteArrayOf(3, 2), pathRequest(1, "bad"), pathRequest(1, "ok")), expected, source)
            if (declared > 0) assertSizeFrame(frames[1], "NZTD", declared)
            val result = frames.takeLast(4)
            assertEquals("NERR", identifier(result[0]))
            assertSizeFrame(result[1], "NZTD", 1)
            assertArrayEquals("NZDC".toByteArray() + 0.toByte(), result[2])
            assertSizeFrame(result[3], "NZDE", 1)
        }
    }

    @Test
    fun `an incomplete helper length fails before the legacy header and releases the reader`() = runBlocking {
        val truncated = CloseTrackingInputStream(ByteArray(Long.SIZE_BYTES - 1))
        val valid = CloseTrackingInputStream(ByteBuffer.allocate(9).putLong(1).put(42).array())
        val shell = object : PrivilegedFileShell by NoPrivilegedFileShell {
            override fun isAuthorized() = true
            override fun openFile(path: String): InputStream = if (path == "bad") truncated else valid
        }
        val frames = exchange(listOf(pathRequest(1, "bad"), pathRequest(1, "ok")), 3, ShellDownloadSource(shell), shell)
        assertEquals("NERR", identifier(frames[0]))
        assertSizeFrame(frames[1], "NZTD", 1)
        assertArrayEquals(byteArrayOf(42), frames[2])
        assertTrue(truncated.closed && valid.closed)
    }

    @Test
    fun `directory pages preserve representable names and mark only the last page`() = runBlocking {
        val directory = "根/"
        val pageHeaderSize = 9 + directory.toByteArray().size
        val fullNames = List(15) { it.toString().padEnd(0xffff, 'x') }
        val spaceLeft = BUFFER_SIZE - pageHeaderSize - fullNames.size * (0xffff + 3)
        val onFirstPage = fullNames + "boundary".padEnd(spaceLeft - 3, 'y')
        val onLastPage = listOf("文".repeat(85), "a" + "文".repeat(85), "子目录")
        val names = onFirstPage + "z".repeat(65536) + onLastPage
        val records = names.joinToString("") { (if (it == "子目录") "1" else "0") + it + '\u0000' }
        val shell = object : PrivilegedFileShell by NoPrivilegedFileShell {
            override fun isAuthorized() = true
            override fun directoryListCommand(path: String) = path
            override suspend fun run(command: String, timeoutMillis: Long, input: File?) =
                ShellCommandResult(if (command == directory) records else "", exitCode = 0, outputComplete = true)
        }
        val frames = exchange(listOf(
            pathRequest(0, directory), byteArrayOf(3, 2), pathRequest(0, directory), pathRequest(0, "empty/")
        ), 5, shell = shell)
        fun assertListing(frame: ByteArray, path: String, last: Boolean?, entries: List<String>) {
            val data = ByteBuffer.wrap(frame)
            assertEquals(if (last == null) "NZFN" else "NZL2", identifier(frame))
            data.position(4)
            if (last != null) assertEquals(if (last) 1 else 0, data.get().toInt())
            assertEquals(path, ByteArray(data.int).also { data.get(it) }.toString(Charsets.UTF_8))
            for (name in entries) {
                assertEquals(if (name == "子目录") 1 else 0, data.get().toInt())
                val size = if (last == null) data.get().toInt() and 255 else data.short.toInt() and 65535
                assertArrayEquals(name.toByteArray(), ByteArray(size).also { data.get(it) })
            }
            assertFalse(data.hasRemaining())
        }
        assertListing(frames[0], directory, null, listOf(onLastPage.first(), "子目录"))
        assertEquals(BUFFER_SIZE, frames[2].size)
        assertListing(frames[2], directory, false, onFirstPage)
        assertListing(frames[3], directory, true, onLastPage)
        assertListing(frames[4], "empty/", true, emptyList())
    }

    @Test
    fun `an oversized error still fits one relay frame and contains valid utf8`() = runBlocking {
        val frames = exchange(listOf(byteArrayOf(3, 2), pathRequest(1, "文".repeat(BUFFER_SIZE / 3 + 1))), 2)
        val failure = frames[1]
        assertEquals("NERR", identifier(failure))
        assertTrue(failure.size in BUFFER_SIZE - 3..BUFFER_SIZE)
        assertArrayEquals(failure, failure.toString(Charsets.UTF_8).toByteArray())
    }

    private fun identifier(frame: ByteArray) = String(frame, 0, 4, Charsets.US_ASCII)
    private fun pathRequest(operation: Int, path: String) = byteArrayOf(operation.toByte()) + path.toByteArray()
    private fun assertSizeFrame(frame: ByteArray, id: String, size: Int) {
        assertEquals(id, identifier(frame))
        assertEquals(12, frame.size)
        assertEquals(size.toLong(), ByteBuffer.wrap(frame, 4, 8).long)
    }

    private fun files(body: ByteArray): DownloadFileSource = object : DownloadFileSource {
        override suspend fun open(path: String): OpenedDownload {
            val bytes = if (path == "empty") byteArrayOf() else body
            val input = object : ByteArrayInputStream(bytes) {
                override fun read(buffer: ByteArray, offset: Int, length: Int) =
                    super.read(buffer, offset, minOf(length, 997))
            }
            return OpenedDownload(input) { bytes.size.toLong() }
        }
    }

    private suspend fun exchange(
        requests: List<ByteArray>,
        expectedResponses: Int,
        downloads: DownloadFileSource = RecordingDownloadSource(emptyMap()),
        shell: PrivilegedFileShell = NoPrivilegedFileShell
    ): List<ByteArray> {
        val output = Collections.synchronizedList(mutableListOf<ByteArray>())
        val messages = requests.map {
            Nezha.IOStreamData.newBuilder().setData(ByteString.copyFrom(it)).build()
        }
        val manager = FileManager(ContextWrapper(null), "test", successfulSession(messages, expectedResponses + 1, output),
            shell = shell, downloads = downloads)
        withTimeout(TEST_TIMEOUT_MS) { manager.run() }
        assertEquals(expectedResponses + 1, output.size)
        assertArrayEquals(byteArrayOf(-1, 5, -1, 5) + "test".toByteArray(), output.first())
        return output.drop(1)
    }

    @Test
    fun `cancellation closes first stream and never opens second`() = runBlocking {
        val firstStream = BlockingInputStream()
        val source = object : DownloadFileSource {
            val openedPaths = Collections.synchronizedList(mutableListOf<String>())

            override suspend fun open(path: String): OpenedDownload {
                openedPaths += path
                val input = if (path == "first") firstStream else ByteArrayInputStream(byteArrayOf(1))
                return OpenedDownload(input) { 1L }
            }
        }
        val manager = FileManager(
            context = ContextWrapper(null),
            streamId = "test-stream",
            openIoStream = cancelledSession(listOf("first", "second")),
            downloads = source
        )
        val session = launch { manager.run() }

        withTimeout(TEST_TIMEOUT_MS) { firstStream.readStarted.await() }
        session.cancel()
        withTimeout(TEST_TIMEOUT_MS) { session.join() }

        assertTrue(firstStream.closed)
        assertEquals(listOf("first"), source.openedPaths)
    }

    @Test
    fun `cancellation closes the privileged pipe while waiting for its length`() = runBlocking {
        val input = BlockingInputStream()
        val shell = object : PrivilegedFileShell by NoPrivilegedFileShell {
            override fun isAuthorized() = true
            override fun openFile(path: String): InputStream = input
        }
        val manager = FileManager(ContextWrapper(null), "test", cancelledSession(listOf("first")), shell = shell)
        val session = launch { manager.run() }
        withTimeout(TEST_TIMEOUT_MS) { input.readStarted.await() }
        session.cancel()
        withTimeout(TEST_TIMEOUT_MS) { session.join() }
        assertTrue(input.closed)
    }

    @Test
    fun `stalled outgoing stream bounds download read ahead`() = runBlocking {
        val firstRead = CompletableDeferred<Unit>()
        val readCount = AtomicInteger()
        val source = object : DownloadFileSource {
            override suspend fun open(path: String): OpenedDownload {
                val input = CountingInputStream(
                    remainingBytes = BUFFER_SIZE * 10,
                    readCount = readCount,
                    firstRead = firstRead
                )
                return OpenedDownload(input) { BUFFER_SIZE * 10L }
            }
        }
        val manager = FileManager(
            context = ContextWrapper(null),
            streamId = "bounded-output",
            openIoStream = {
                flow {
                    emit(downloadRequest("large"))
                    awaitCancellation()
                }
            },
            downloads = source
        )
        val session = launch { manager.run() }

        try {
            withTimeout(TEST_TIMEOUT_MS) { firstRead.await() }
            // Nothing collects the outgoing flow, so a correct download blocks on send after one
            // buffer and never reads again. Proving a read does not happen needs a window to
            // observe across; this one only has to be long enough that an unbounded reader would
            // have run away with a 10-buffer source. A fully deterministic version would need
            // FileManager to take an injectable dispatcher, which it does not.
            delay(READ_AHEAD_SETTLE_MS)
            assertEquals(
                "download continued reading while its bounded output channel was full",
                1,
                readCount.get()
            )
        } finally {
            session.cancel()
            withTimeout(TEST_TIMEOUT_MS) { session.join() }
        }
    }

    private fun successfulSession(
        requests: List<Nezha.IOStreamData>,
        expectedOutputFrames: Int,
        output: MutableList<ByteArray>
    ): (Flow<Nezha.IOStreamData>) -> Flow<Nezha.IOStreamData> = { outgoing ->
        channelFlow {
            val outputComplete = CompletableDeferred<Unit>()
            val outputJob = launch {
                outgoing.collect { message ->
                    val bytes = message.data.toByteArray()
                    if (bytes.isNotEmpty()) {
                        output += bytes
                        if (output.size == expectedOutputFrames) outputComplete.complete(Unit)
                    }
                }
            }
            try {
                requests.forEach { send(it) }
                withTimeout(TEST_TIMEOUT_MS) { outputComplete.await() }
            } finally {
                outputJob.cancelAndJoinSafely()
            }
        }
    }

    private fun cancelledSession(
        downloads: List<String>
    ): (Flow<Nezha.IOStreamData>) -> Flow<Nezha.IOStreamData> = { outgoing ->
        channelFlow {
            val outputJob = launch { outgoing.collect {} }
            try {
                downloads.forEach { send(downloadRequest(it)) }
                withTimeout(TEST_TIMEOUT_MS) { awaitCancellation() }
            } finally {
                outputJob.cancelAndJoinSafely()
            }
        }
    }

    private suspend fun Job.cancelAndJoinSafely() {
        cancel()
        withContext(NonCancellable) {
            withTimeout(TEST_TIMEOUT_MS) { join() }
        }
    }

    private fun assertDownload(
        frames: List<ByteArray>,
        headerIndex: Int,
        expectedData: ByteArray
    ): Int {
        val header = frames[headerIndex]
        assertTrue(header.copyOfRange(0, 4).contentEquals(FILE_DATA_MAGIC))
        val declaredSize = ByteBuffer.wrap(header, 4, 8).order(ByteOrder.BIG_ENDIAN).long
        assertEquals(expectedData.size.toLong(), declaredSize)

        var frameIndex = headerIndex + 1
        var received = 0
        val data = ByteArray(expectedData.size)
        while (received < declaredSize) {
            val frame = frames[frameIndex++]
            assertFalse(
                "next header arrived before declared data was complete",
                frame.size >= FILE_DATA_MAGIC.size
                        && frame.copyOfRange(0, FILE_DATA_MAGIC.size).contentEquals(FILE_DATA_MAGIC)
            )
            frame.copyInto(data, destinationOffset = received)
            received += frame.size
        }
        assertEquals(declaredSize, received.toLong())
        assertArrayEquals(expectedData, data)
        return frameIndex
    }

    private fun downloadRequest(path: String): Nezha.IOStreamData =
        Nezha.IOStreamData.newBuilder()
            .setData(ByteString.copyFrom(byteArrayOf(0x01) + path.toByteArray()))
            .build()

    private class RecordingDownloadSource(
        private val files: Map<String, ByteArray>
    ) : DownloadFileSource {
        val openedPaths = Collections.synchronizedList(mutableListOf<String>())
        val openedStreams = Collections.synchronizedList(mutableListOf<CloseTrackingInputStream>())

        override suspend fun open(path: String): OpenedDownload? {
            val bytes = files[path] ?: return null
            openedPaths += path
            val input = CloseTrackingInputStream(bytes).also { openedStreams += it }
            return OpenedDownload(input) { bytes.size.toLong() }
        }
    }

    private class CloseTrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        @Volatile var closed = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }

    private class BlockingInputStream : InputStream() {
        val readStarted = CompletableDeferred<Unit>()
        private val closeSignal = CountDownLatch(1)

        @Volatile var closed = false
            private set

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            readStarted.complete(Unit)
            if (!closeSignal.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("cancellation did not close the blocked download")
            }
            throw IOException("stream closed")
        }

        override fun close() {
            closed = true
            closeSignal.countDown()
        }
    }

    private class CountingInputStream(
        remainingBytes: Int,
        private val readCount: AtomicInteger,
        private val firstRead: CompletableDeferred<Unit>
    ) : InputStream() {
        private var remaining = remainingBytes

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining == 0) return -1
            val bytesRead = minOf(length, remaining)
            remaining -= bytesRead
            readCount.incrementAndGet()
            firstRead.complete(Unit)
            return bytesRead
        }
    }

    private companion object {
        const val BUFFER_SIZE = 1024 * 1024
        const val TEST_TIMEOUT_MS = 5_000L

        /** How long a runaway reader is given to reveal itself; see the read-ahead test. */
        const val READ_AHEAD_SETTLE_MS = 250L
        val FILE_DATA_MAGIC = byteArrayOf(0x4E, 0x5A, 0x54, 0x44)
    }
}
