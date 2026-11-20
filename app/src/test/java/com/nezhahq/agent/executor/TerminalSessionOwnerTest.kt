package com.nezhahq.agent.executor

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TerminalSessionOwnerTest {
    @Test fun failedShutdownRetainsTheSessionUntilRetrySucceeds() = runBlocking {
        val owner = TerminalSessionOwner()
        val backend = StubShell()
        owner.open { backend }
        assertTrue(runCatching { owner.close() }.exceptionOrNull() is TerminalShutdownPendingException)
        assertEquals(1, owner.retainedCount)
        backend.fail = false
        owner.close()
        owner.close()
        assertEquals(0, owner.retainedCount)
        assertEquals(2, backend.closeCalls)
        assertTrue(runCatching { owner.open { error("Must not reopen a stopped owner") } }.isFailure)
    }

    @Test fun failedSessionCannotBypassCapacityAndANewOpenRetriesRetiredCleanup() = runBlocking {
        val owner = TerminalSessionOwner(1)
        val backend = StubShell()
        val first = owner.open { backend }
        assertTrue(runCatching { first.close() }.isFailure)
        var replacements = 0
        assertTrue(runCatching { owner.open { replacements++; StubShell() } }.isFailure)
        assertEquals(0, replacements)
        assertEquals(1, owner.retainedCount)
        backend.fail = false
        owner.open { replacements++; StubShell().apply { fail = false } }
        assertEquals(1, replacements)
        assertEquals(1, owner.retainedCount)
        owner.close()
        assertEquals(0, owner.retainedCount)
    }

    @Test fun cancellationDuringLaunchCannotOrphanTheCreatedShell() = runBlocking {
        val owner = TerminalSessionOwner(1)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backend = StubShell().apply { fail = false }
        val opening = launch {
            owner.open { started.complete(Unit); release.await(); backend }
        }
        withTimeout(5_000) { started.await() }
        assertEquals(1, owner.retainedCount)
        opening.cancel()
        release.complete(Unit)
        withTimeout(5_000) { opening.cancelAndJoin() }
        assertEquals(0, owner.retainedCount)
        assertEquals(1, backend.closeCalls)
    }

    @Test fun anAlreadyCancelledRequestCannotStartANewShell() = runBlocking {
        val owner = TerminalSessionOwner()
        var starts = 0
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext[Job]!!.cancel()
            owner.open { starts++; StubShell() }
        }
        request.join()
        assertEquals(0, starts)
        assertEquals(0, owner.retainedCount)
    }

    private class StubShell : TerminalShell {
        override val type = "stub"
        var fail = true
        var closeCalls = 0
        override suspend fun run(output: suspend (ByteArray) -> Unit) = Unit
        override suspend fun execute(command: String) = 0
        override suspend fun interrupt() = false
        override suspend fun close() {
            closeCalls++
            if (fail) throw IOException("cleanup pending")
        }
    }
}
