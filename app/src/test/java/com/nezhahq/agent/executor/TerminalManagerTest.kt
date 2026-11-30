package com.nezhahq.agent.executor

import com.google.protobuf.ByteString
import com.nezhahq.agent.SilentLoggerRule
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import proto.Nezha.IOStreamData

class TerminalManagerTest {
    @get:Rule val logger = SilentLoggerRule()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun fullCommandQueueStillAcceptsInterruptAndClosesOwnedWork() = runBlocking {
        val input = Channel<IOStreamData>(Channel.UNLIMITED)
        val started = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val backpressure = CompletableDeferred<Unit>()
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val frames = Collections.synchronizedList(mutableListOf<ByteArray>())
        val backend = object : TerminalShell {
            override val type = "test"
            override suspend fun run(output: suspend (ByteArray) -> Unit) { awaitCancellation() }
            override suspend fun execute(command: String): Int {
                if (command == ":") return 0
                executed += command
                started.complete(Unit)
                interrupted.await()
                awaitCancellation()
            }
            override suspend fun interrupt(): Boolean { interrupted.complete(Unit); return true }
            override suspend fun close() { closed.complete(Unit) }
        }
        val manager = TerminalManager("test-stream", { outgoing -> channelFlow {
            val collector = launch { outgoing.collect { data ->
                frames += data.data.toByteArray()
                if (data.data.toStringUtf8().contains("命令队列已满")) backpressure.complete(Unit)
            } }
            try { for (data in input) send(data) }
            finally { collector.cancel() }
        } }, { backend }, { error("Unexpected virtual command") })
        val running = launch { manager.run() }
        try {
            input.send(frame("cat 中文😀.txt\r"))
            withTimeout(5_000) { started.await() }
            repeat(20) { input.send(frame("echo queued$it\r")) }
            withTimeout(5_000) { backpressure.await() }
            input.send(frame("\u0003"))
            withTimeout(5_000) { interrupted.await() }
        } finally {
            input.close()
            withTimeout(5_000) { running.join(); closed.await() }
        }
        assertEquals(listOf("cat 中文😀.txt"), executed)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 5, 0xFF.toByte(), 5) + "test-stream".toByteArray(), frames.first())
        assertTrue(running.children.none())
    }

    private fun frame(text: String) = IOStreamData.newBuilder()
        .setData(ByteString.copyFrom(byteArrayOf(0) + text.toByteArray())).build()
}
