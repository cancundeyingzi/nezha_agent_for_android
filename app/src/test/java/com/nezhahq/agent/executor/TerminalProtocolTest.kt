package com.nezhahq.agent.executor

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class TerminalProtocolTest {
    private val token = "terminalProtocolTestToken"
    private fun marker(body: String) = "\u001eNEZHA_$token:$body\u001f\n".toByteArray()

    @Test fun everySplitPreservesOutputAndRecognizesIdentityAndCompletion() {
        val bytes = "中文\n".toByteArray() + marker("READY:1234:1234:1234:9876:10000") +
            "hello".toByteArray() + marker("DONE:17:130") + "\nend".toByteArray()
        for (split in 0..bytes.size) {
            val protocol = TerminalProtocol(token)
            val events = protocol.accept(bytes.copyOfRange(0, split)) + protocol.accept(bytes.copyOfRange(split, bytes.size))
            val content = events.filterIsInstance<TerminalOutput.Bytes>().fold(ByteArray(0)) { total, event -> total + event.value }
            assertArrayEquals("中文\nhello\nend".toByteArray(), content)
            assertEquals(listOf(TerminalOutput.Ready(TerminalIdentity(1234, 1234, 1234, 9876, 10000))),
                events.filterIsInstance<TerminalOutput.Ready>())
            assertEquals(listOf(TerminalOutput.Complete(17, 130)), events.filterIsInstance<TerminalOutput.Complete>())
        }
    }

    @Test fun unrelatedMarkersAndPartialPrefixesStayOrdinaryOutput() {
        val input = "x\u001eNEZHx\u001eNEZHA_other:DONE:1:0\u001fy".toByteArray()
        val protocol = TerminalProtocol(token)
        val events = input.flatMap { protocol.accept(byteArrayOf(it)) }
        assertArrayEquals(input, events.filterIsInstance<TerminalOutput.Bytes>()
            .fold(ByteArray(0)) { total, event -> total + event.value })
    }

    @Test fun invalidIdentityCannotBecomeASignalTarget() {
        for (record in listOf("READY:1:1:1:1:10000", "READY:123:2:2:1:10000", "READY:123:123:123:0:10000", "READY:-1:-1:-1:1:10000", "READY:123:123:123:1:-1")) {
            assertThrows(IOException::class.java) { TerminalProtocol(token).accept(marker(record)) }
        }
    }

    @Test fun onlyKnownSignalsCanBeSentToAVerifiedSession() {
        val identity = TerminalIdentity(1234, 1234, 1234, 9876, 10000)
        val script = terminalSignalScript(identity, "INT", "/data/app/test base.apk")
        assertTrue(script.contains("CLASSPATH='/data/app/test base.apk'"))
        assertTrue(script.contains("9876"))
        assertTrue(script.endsWith("signal 10000 1234 9876 INT"))
        assertThrows(IllegalArgumentException::class.java) { terminalSignalScript(identity, "TERM; other", "/test.apk") }
    }
}
