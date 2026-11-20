package com.nezhahq.agent.executor

import com.nezhahq.agent.mcp.helper.HelperSessionIdentity
import com.nezhahq.agent.mcp.transport.ApplicationProcessExitProof
import com.nezhahq.agent.mcp.transport.ApplicationProcessIdentity
import com.nezhahq.agent.util.ShellCommandResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TerminalProcessExitProofTest {
    private val identity = TerminalIdentity(1234, 1234, 1234, 9876, 10000)
    private val observed = ApplicationProcessIdentity(10000,
        HelperSessionIdentity.Snapshot(1234, 1234, 1234, 9876, 'S', 100))

    @Test fun changedOrDeadReadyIdentityCannotTransferOriginalChildOwnership() {
        val changes: List<(ApplicationProcessIdentity) -> ApplicationProcessIdentity> = listOf(
            { it.copy(uid = 2000) }, { it.copy(stat = it.stat.copy(pid = 4321)) },
            { it.copy(stat = it.stat.copy(processGroupId = 4321)) },
            { it.copy(stat = it.stat.copy(sessionId = 4321)) },
            { it.copy(stat = it.stat.copy(startTimeTicks = 9877)) },
            { it.copy(stat = it.stat.copy(state = 'Z')) }
        )
        changes.forEach { change ->
            var transfers = 0
            val child = childProof(prepare = { transfers++; true })
            assertTrue(runCatching { DetachedTerminalExitProof(child) { change(observed) }.bind(identity) }.isFailure)
            assertEquals(0, transfers)
        }
        val rejected = DetachedTerminalExitProof(childProof(prepare = { false })) { observed }
        assertTrue(runCatching { rejected.bind(identity) }.isFailure)
    }

    @Test fun onlyTheOriginalNativeWaitProofCanConfirmTerminalExit() {
        var confirmed = false
        var prepared: ApplicationProcessIdentity? = null
        val proof = DetachedTerminalExitProof(childProof(
            prepare = { prepared = it; true }, confirm = { confirmed })) { observed }
        proof.bind(identity)
        assertEquals(observed, prepared)
        assertFalse(proof.confirmExited())
        confirmed = true
        assertTrue(proof.confirmExited())
        val unreadable = DetachedTerminalExitProof(childProof(confirm = { throw IOException("unreadable") })) { observed }
        assertTrue(runCatching { unreadable.confirmExited() }.isFailure)
    }

    @Test(timeout = 10000) fun killingTheGroupReapsItsOriginalChildBeforeWaitingForGroupAbsence() = runBlocking {
        val token = "terminalReaperRegression"
        val process = PendingProcess("\u001eNEZHA_$token:READY:1234:1234:1234:9876:10000\u001f\n")
        val killed = AtomicBoolean()
        val reaped = CompletableDeferred<Unit>()
        var bound: TerminalIdentity? = null
        val exitProof = object : TerminalProcessExitProof {
            override fun bind(identity: TerminalIdentity) { bound = identity }
            override fun confirmExited(): Boolean {
                if (!killed.get()) return false
                process.exited = true
                reaped.complete(Unit)
                return true
            }
        }
        val shell = ProcessTerminalShell(process, "stub", { target, signal, _ ->
            assertEquals(identity, target)
            assertEquals("KILL", signal)
            killed.set(true)
            // Mirrors kill(-pgid, 0): the group still exists until its zombie leader is reaped.
            withTimeout(2_000) { reaped.await() }
            ShellCommandResult(exitCode = 0, outputComplete = true)
        }, protocol = TerminalProtocol(token), launchCommand = ":", exitProof = exitProof)
        shell.run {}
        assertEquals(identity, bound)
        shell.close()
        shell.close()
        assertTrue(process.exited)
        assertEquals(1, process.destroys)
    }

    private fun childProof(
        prepare: (ApplicationProcessIdentity) -> Boolean = { true },
        confirm: () -> Boolean = { false }
    ) = object : ApplicationProcessExitProof {
        override fun prepareForRequest(identity: ApplicationProcessIdentity) = prepare(identity)
        override fun confirmExited() = confirm()
        override fun destroyUnaccepted() = Unit
    }

    private class PendingProcess(payload: String) : Process() {
        private val stdin = ByteArrayOutputStream()
        private val stdout = ByteArrayInputStream(payload.toByteArray())
        var exited = false
        var destroys = 0
        override fun getOutputStream() = stdin
        override fun getInputStream() = stdout
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun exitValue(): Int = if (exited) 0 else throw IllegalThreadStateException()
        override fun waitFor() = exitValue()
        override fun destroy() { destroys++; exited = true }
    }
}
