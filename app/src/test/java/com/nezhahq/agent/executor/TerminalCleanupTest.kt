package com.nezhahq.agent.executor

import com.nezhahq.agent.util.ShellCommandResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TerminalCleanupTest {
    private val token = "terminalCleanupTestToken"
    private val success = ShellCommandResult(exitCode = 0, outputComplete = true)

    @Test fun failedSignalKeepsOwnershipAndCanBeRetried() = runBlocking {
        val process = StubProcess()
        val attempts = AtomicInteger()
        val shell = ProcessTerminalShell(process, "stub", { _, _, _ ->
            if (attempts.incrementAndGet() == 1) ShellCommandResult() else success
        }, protocol = TerminalProtocol(token), launchCommand = ":")
        shell.run { }
        assertTrue(runCatching { shell.close() }.exceptionOrNull() is TerminalShutdownPendingException)
        assertEquals(0, process.destroyCalls)
        assertTrue(runCatching { shell.execute("echo rejected") }.isFailure)
        shell.close()
        shell.close()
        assertEquals(2, attempts.get())
        assertEquals(1, process.destroyCalls)
        assertEquals(listOf(1, 1, 1), process.getters.toList())
    }

    @Test fun throwingSignalIsAlsoRetryable() = runBlocking {
        val process = StubProcess()
        val attempts = AtomicInteger()
        val shell = ProcessTerminalShell(process, "stub", { _, _, _ ->
            if (attempts.incrementAndGet() == 1) throw IOException("unavailable")
            success
        }, protocol = TerminalProtocol(token), launchCommand = ":")
        shell.run { }
        assertTrue(runCatching { shell.close() }.exceptionOrNull() is TerminalShutdownPendingException)
        shell.close()
        assertEquals(2, attempts.get())
    }

    @Test fun concurrentClosersShareTheSameSuccessfulCleanup() = runBlocking {
        val process = StubProcess()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val shell = ProcessTerminalShell(process, "stub", { _, _, _ ->
            attempts.incrementAndGet()
            started.complete(Unit)
            release.await()
            success
        }, protocol = TerminalProtocol(token), launchCommand = ":")
        shell.run { }
        val first = async(Dispatchers.IO) { shell.close() }
        withTimeout(5_000) { started.await() }
        val second = async(Dispatchers.IO) { shell.close() }
        release.complete(Unit)
        withTimeout(5_000) { first.await(); second.await() }
        assertEquals(1, attempts.get())
        assertEquals(1, process.destroyCalls)
    }

    @Test fun failedStreamCloseDoesNotRepeatConfirmedGroupTermination() = runBlocking {
        val process = StubProcess(failFirstClose = true)
        val attempts = AtomicInteger()
        val shell = ProcessTerminalShell(process, "stub", { _, _, _ -> attempts.incrementAndGet(); success },
            protocol = TerminalProtocol(token), launchCommand = ":")
        shell.run { }
        assertTrue(runCatching { shell.close() }.exceptionOrNull() is TerminalShutdownPendingException)
        shell.close()
        assertEquals(1, attempts.get())
        assertEquals(1, process.destroyCalls)
        assertEquals(2, process.stdinCloses)
    }

    @Test fun missingStartupIdentityRequiresLauncherExitProof() = runBlocking {
        val process = StubProcess(ready = false)
        val shell = ProcessTerminalShell(process, "stub", { _, _, _ -> error("No verified identity") },
            protocol = TerminalProtocol(token), launchCommand = ":")
        shell.run { }
        assertTrue(runCatching { shell.close() }.exceptionOrNull() is TerminalShutdownPendingException)
        assertEquals(0, process.destroyCalls)
        process.finished = true
        shell.close()
        assertEquals(1, process.destroyCalls)
    }

    private inner class StubProcess(ready: Boolean = true, private val failFirstClose: Boolean = false) : Process() {
        val getters = IntArray(3)
        var destroyCalls = 0
        var stdinCloses = 0
        var finished = false
        private val input = ByteArrayInputStream(if (ready) {
            "\u001eNEZHA_$token:READY:1234:1234:1234:9876:10000\u001f\n".toByteArray()
        } else ByteArray(0))
        private val output = object : ByteArrayOutputStream() {
            override fun close() {
                stdinCloses++
                if (failFirstClose && stdinCloses == 1) throw IOException("synthetic close failure")
                super.close()
            }
        }
        override fun getOutputStream(): OutputStream { getters[0]++; return output }
        override fun getInputStream(): ByteArrayInputStream { getters[1]++; return input }
        override fun getErrorStream(): ByteArrayInputStream { getters[2]++; return ByteArrayInputStream(ByteArray(0)) }
        override fun exitValue(): Int = if (finished) 0 else throw IllegalThreadStateException("running")
        override fun waitFor() = exitValue()
        override fun destroy() { destroyCalls++; finished = true }
    }
}
