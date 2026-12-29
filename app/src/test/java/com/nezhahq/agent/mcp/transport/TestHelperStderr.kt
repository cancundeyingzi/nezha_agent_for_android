package com.nezhahq.agent.mcp.transport

import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/** Don't let instant fake handshakes fill the shared diagnostic queue between test cases. */
internal class TestHelperStderr : ByteArrayInputStream(ByteArray(0)) {
    private val consumed = CompletableDeferred<Unit>()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val result = super.read(b, off, len)
        consumed.complete(Unit)
        return result
    }

    suspend fun awaitRead() = withTimeout(5_000) { consumed.await() }
}
