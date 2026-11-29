package com.nezhahq.agent.executor

import android.content.ContextWrapper
import com.google.protobuf.ByteString
import com.nezhahq.agent.SilentLoggerRule
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import proto.Nezha.IOStreamData

class FileDownloadIntegrityTest {
    @get:Rule val logger = SilentLoggerRule()

    @Test fun shortGrowingOrFailedCommandCannotDeliverACompletedFile() = runBlocking {
        for ((bytes, declared, failedExit) in listOf(
            Triple("ab", 3L, false), Triple("abcd", 3L, false), Triple("abc", 3L, true)
        )) {
            val opened = mutableListOf<String>()
            var inputClosed = false
            val source = object : DownloadFileSource {
                override suspend fun open(path: String): OpenedDownload {
                    opened += path
                    val input = object : ByteArrayInputStream(bytes.toByteArray()) {
                        override fun close() { inputClosed = true; super.close() }
                    }
                    return OpenedDownload(input) { declared }
                }
                override suspend fun verifyComplete(input: InputStream) {
                    if (failedExit) throw IOException("reader exit 1")
                }
            }
            val output = exchange(source)
            assertEquals("NZTD", output[1].copyOfRange(0, 4).toString(Charsets.UTF_8))
            assertTrue(output.last().toString(Charsets.UTF_8).startsWith("NERR"))
            assertTrue(output.drop(2).dropLast(1).sumOf { it.size } < declared)
            assertEquals(listOf("first"), opened)
            assertTrue(inputClosed)
        }
    }

    @Test fun legacyErrorCanNeverBeAcceptedAsTheLastContentChunk() = runBlocking {
        val relayChunk = 1024 * 1024
        val maxErrorFrame = 16 * 1024
        suspend fun failedDownload(declared: Int): List<ByteArray> = exchange(object : DownloadFileSource {
            override suspend fun open(path: String) =
                OpenedDownload(ByteArrayInputStream(ByteArray(declared))) { declared.toLong() }
            override suspend fun verifyComplete(input: InputStream) {
                throw IOException("x".repeat(maxErrorFrame))
            }
        })
        val usualErrorSize = failedDownload(1).last().size
        assertTrue(usualErrorSize in 5..maxErrorFrame)
        for (sent in listOf(0, relayChunk)) {
            val declared = sent + usualErrorSize
            val output = failedDownload(declared)
            assertEquals(sent, output.drop(2).dropLast(1).sumOf { it.size })
            val error = output.last()
            assertTrue(error.toString(Charsets.UTF_8).startsWith("NERR"))
            assertTrue(error.size in 5..maxErrorFrame)
            assertNotEquals(declared - sent, error.size)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun exchange(source: DownloadFileSource): List<ByteArray> {
        val output = mutableListOf<ByteArray>()
        val halfClosed = CompletableDeferred<Unit>()
        val manager = FileManager(ContextWrapper(null), "integrity", { outgoing -> channelFlow {
            val collector = launch {
                outgoing.collect { output += it.data.toByteArray() }
                halfClosed.complete(Unit)
            }
            try {
                for (path in listOf("first", "second")) {
                    send(IOStreamData.newBuilder().setData(ByteString.copyFrom(byteArrayOf(1) + path.toByteArray())).build())
                }
                withTimeout(5_000) { halfClosed.await() }
            } finally { collector.cancel() }
        } }, downloads = source)
        withTimeout(5_000) { manager.run() }
        assertTrue("v1 did not close the outgoing stream after NERR", halfClosed.isCompleted)
        return output
    }
}
