package com.nezhahq.agent.executor

import com.google.protobuf.ByteString
import com.nezhahq.agent.util.CapturedProcess
import com.nezhahq.agent.util.RootShell
import com.nezhahq.agent.util.ShellCommandResult
import com.nezhahq.agent.util.PersistentShell
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import proto.Nezha.IOStreamData

class TerminalRevocationTest {
    private val token = "terminalRevocationToken"
    private val target = TerminalIdentity(1234, 1234, 1234, 9876, 0)
    private val success = ShellCommandResult(exitCode = 0, outputComplete = true)

    @After fun signalHelpersAreReleased() = runBlocking {
        withTimeout(5_000) { while (TerminalSignalRunner.retainedHelpers != 0) delay(10) }
    }

    @Test(timeout = 15000) fun failedRemoteStreamClosesShellWhileCommandWriteIsBlockedAndReleasesCapacity() = runBlocking {
        val owner = TerminalSessionOwner(1)
        val writeBlocked = CompletableDeferred<Unit>()
        val signalBudgets = mutableMapOf<String, Long>()
        val process = RunningProcess { text ->
            if (text.startsWith("1\n")) record("DONE:1:0") // Complete the manager's startup probe.
            if (text.startsWith("2\n")) {
                assertTrue(text.contains("pwd"))
                writeBlocked.complete(Unit)
                check(destroyed.await(10, TimeUnit.SECONDS)) { "The blocked writer outlived its terminal" }
                throw IOException("stdin closed")
            }
        }
        val manager = TerminalManager("terminal", { outgoing -> flow {
            outgoing.first()
            emit(IOStreamData.newBuilder().setData(ByteString.copyFromUtf8("\u0000pwd\r")).build())
            writeBlocked.await()
            emit(IOStreamData.newBuilder().setData(ByteString.copyFromUtf8("\u0000\u0003")).build())
            assertEquals(1, owner.retainedCount)
            throw IOException("remote stream failed")
        } }, { owner.open {
            ProcessTerminalShell(process, "stub", { identity, signal, timeout ->
                assertEquals(target, identity)
                signalBudgets[signal] = timeout
                success
            }, protocol = TerminalProtocol(token), launchCommand = ":")
        } }, { error("Unexpected virtual command") })

        withTimeout(5_000) { manager.run() }

        assertTrue(writeBlocked.isCompleted)
        // API 36 took 2.4 s just to enter the helper. KILL then allows 1 s for verified group exit.
        assertEquals(mapOf("INT" to 5_000L, "KILL" to 5_000L), signalBudgets)
        assertEquals(1, process.destroyCalls.get())
        assertEquals(0, owner.retainedCount)
        owner.open {
            ProcessTerminalShell(exitedProcess(), "stub", { _, _, _ -> error("Unused shell") }, launchCommand = ":")
        }.close()
    }

    @Test(timeout = 15000) fun rootDetachmentRejectsCommandsBeforeCleaningTheOriginalGroupAndAllowsRestart() = runBlocking {
        val registry = RootShell::class.java.getDeclaredField("terminalProcesses").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val terminals = registry.get(RootShell) as MutableSet<TerminalPrivilege>
        val shellField = RootShell::class.java.getDeclaredField("persistentShell").apply { isAccessible = true }
        val originalShell = shellField.get(RootShell)
        val lifecycle = checkNotNull(RootShell::class.java.getDeclaredField("authorizationLifecycleLock")
            .apply { isAccessible = true }.get(RootShell))
        val detach = RootShell::class.java.getDeclaredMethod("detachLegacyResources").apply { isAccessible = true }
        val owner = TerminalSessionOwner(1)
        val process = RunningProcess()
        val enteredCleanup = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val privilege = TerminalPrivilege(CapturedProcess.capture(process), "su", 0, { true },
            { identity, signal, _ ->
                assertEquals(target, identity)
                assertEquals("KILL", signal)
                attempts.incrementAndGet()
                enteredCleanup.complete(Unit)
                finishCleanup.await()
                success
            }, { synchronized(lifecycle) { terminals -= it } })
        synchronized(lifecycle) { terminals += privilege }
        val terminal = owner.open { shell(privilege) }
        val runner = async(Dispatchers.IO) { runCatching { terminal.run {} } }
        val command = async { runCatching { terminal.execute("sleep forever") } }
        try {
            withTimeout(5_000) { process.commandWritten.await() }
            val resources = synchronized(lifecycle) { detach.invoke(RootShell) }
            assertEquals(0, process.destroyCalls.get())
            assertTrue(runCatching { privilege.requireAuthorized() }.isFailure)
            resources.javaClass.getDeclaredMethod("close").apply { isAccessible = true }.invoke(resources)
            withTimeout(5_000) { enteredCleanup.await() }
            assertTrue(runCatching { terminal.execute("must never run") }.isFailure)
            assertTrue(runCatching { terminal.interrupt() }.isFailure)
            assertFalse(process.written().contains("must never run"))
            assertEquals(0, process.destroyCalls.get())
            finishCleanup.complete(Unit)
            withTimeout(5_000) { runner.await(); command.await(); while (owner.retainedCount != 0) delay(10) }
            terminal.close()
            owner.close()
            assertEquals(1, attempts.get())
            assertEquals(1, process.destroyCalls.get())
            // A replacement runtime is permitted only after the previous owner confirms cleanup.
            val replacement = TerminalSessionOwner(1)
            replacement.open { shell(TerminalPrivilege(CapturedProcess.capture(RunningProcess()), "su", 0,
                { true }, { _, _, _ -> success }, {})) }
            replacement.close()
            assertEquals(0, replacement.retainedCount)
        } finally {
            finishCleanup.complete(Unit)
            owner.close()
            synchronized(lifecycle) {
                terminals -= privilege
                (shellField.get(RootShell) as PersistentShell).shutdown()
                shellField.set(RootShell, originalShell)
            }
        }
    }

    @Test(timeout = 15000) fun unavailableCapturedBackendRetainsLiveLeaderAndCapacityUntilRetry() = runBlocking {
        val owner = TerminalSessionOwner(1)
        val process = RunningProcess()
        val attempted = CompletableDeferred<Unit>()
        var available = false
        val privilege = TerminalPrivilege(CapturedProcess.capture(process), "shizuku", 0, { true },
            { _, _, _ -> attempted.complete(Unit); if (!available) throw IOException("captured Binder unavailable"); success }, {})
        val terminal = owner.open { shell(privilege) }
        val runner = async(Dispatchers.IO) { runCatching { terminal.run {} } }
        val command = async { runCatching { terminal.execute("sleep forever") } }
        withTimeout(5_000) { process.commandWritten.await() }
        privilege.revoke().invoke()
        withTimeout(5_000) { attempted.await() }
        assertTrue(runCatching { owner.close() }.exceptionOrNull() is TerminalShutdownPendingException)
        assertEquals(1, owner.retainedCount)
        assertEquals(0, process.destroyCalls.get())
        assertEquals(0, process.streamCloses.get())
        assertTrue(runCatching { terminal.execute("must never run") }.isFailure)
        available = true
        owner.close()
        owner.close()
        withTimeout(5_000) { runner.await(); command.await() }
        assertEquals(0, owner.retainedCount)
        assertEquals(1, process.destroyCalls.get())
    }

    @Test(timeout = 15000) fun revocationBeforeOwnershipRegistrationCannotLaunchBootstrapOrLeakCapacity() = runBlocking {
        val owner = TerminalSessionOwner(1)
        val process = RunningProcess()
        val privilege = TerminalPrivilege(CapturedProcess.capture(process), "su", 0, { false },
            { _, _, _ -> error("No terminal identity was established") }, {})
        privilege.revoke().invoke()
        val terminal = owner.open { shell(privilege) }
        assertTrue(runCatching { terminal.run {} }.isFailure)
        withTimeout(5_000) { while (owner.retainedCount != 0) delay(10) }
        owner.close()
        assertEquals("", process.written())
        assertEquals(1, process.destroyCalls.get())
    }

    @Test(timeout = 15000) fun revocationDuringBootstrapStillBindsIdentityAndCleansTheStartedGroup() = runBlocking {
        val process = RunningProcess(ready = false)
        val cleaned = CompletableDeferred<TerminalIdentity>()
        val privilege = TerminalPrivilege(CapturedProcess.capture(process), "su", 0, { true },
            { identity, signal, _ -> assertEquals("KILL", signal); cleaned.complete(identity); success }, {})
        val owner = TerminalSessionOwner()
        val terminal = owner.open { shell(privilege) }
        val runner = async(Dispatchers.IO) { runCatching { terminal.run {} } }
        withTimeout(5_000) { process.bootstrapWritten.await() }
        privilege.revoke().invoke()
        process.ready()
        assertEquals(target, withTimeout(5_000) { cleaned.await() })
        owner.close()
        withTimeout(5_000) { runner.await() }
        assertEquals(0, owner.retainedCount)
        assertEquals(1, process.destroyCalls.get())
    }

    @Test(timeout = 15000) fun cleanupIdentityCannotBeReboundAndInterruptCannotUseTheCleanupException() = runBlocking {
        val received = mutableListOf<TerminalIdentity>()
        val privilege = TerminalPrivilege(CapturedProcess.capture(RunningProcess()), "su", 0, { true },
            { identity, _, _ -> received += identity; success }, {})
        assertTrue(runCatching { privilege.bind(target.copy(uid = 2000)) }.isFailure)
        privilege.bind(target)
        assertTrue(runCatching { privilege.bind(target.copy(started = 9999)) }.isFailure)
        privilege.revoke().invoke()
        assertTrue(runCatching { privilege.interrupt(100) }.isFailure)
        privilege.terminate(100)
        assertEquals(listOf(target), received)
        privilege.process.destroy()
    }

    @Test(timeout = 15000) fun repeatedRevocationNotifiesTheOwnerOnlyOnce() {
        val notifications = AtomicInteger()
        val process = RunningProcess()
        val privilege = TerminalPrivilege(CapturedProcess.capture(process), "su", 0, { true },
            { _, _, _ -> success }, {})
        privilege.onRevoked { notifications.incrementAndGet() }
        repeat(100) { privilege.revoke().invoke() }
        assertEquals(1, notifications.get())
        process.destroy()
    }

    @Test(timeout = 15000) fun blockedCleanupLaunchReportsTimeoutAndDestroysItsLateProcess() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val process = RunningProcess()
        val call = async {
            TerminalSignalRunner.run(250, "must not execute after deadline") {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                process
            }
        }
        try {
            withTimeout(5_000) { entered.await() }
            assertTrue(withTimeout(2_000) { call.await() }.timedOut)
            assertEquals(0, process.destroyCalls.get())
        } finally {
            release.countDown()
        }
        withTimeout(5_000) { while (process.destroyCalls.get() == 0) delay(10) }
        assertEquals(1, process.destroyCalls.get())
        assertEquals("", process.written())
    }

    @Test(timeout = 15000) fun blockedHelperDestroyCannotBlockTheCleanupDeadline() = runBlocking {
        val destroying = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val finished = CompletableDeferred<Unit>()
        val process = object : Process() {
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun exitValue() = 0
            override fun waitFor() = 0
            override fun destroy() {
                destroying.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                finished.complete(Unit)
            }
        }
        val call = async { TerminalSignalRunner.run(250, "fixed-cleanup") { process } }
        try {
            withTimeout(5_000) { destroying.await() }
            assertTrue(withTimeout(2_000) { call.await() }.timedOut)
        } finally {
            release.countDown()
        }
        withTimeout(5_000) { finished.await() }
    }

    @Test(timeout = 15000) fun timedOutReadsAreDestroyedAndBothSignalWorkersCanBeUsedAgain() = runBlocking {
        val readers = List(2) { CompletableDeferred<Unit>() }
        val destroyed = List(2) { CompletableDeferred<Unit>() }
        val calls = List(2) { index ->
            async {
                TerminalSignalRunner.run(250, "fixed-cleanup") {
                    val stopped = CountDownLatch(1)
                    object : Process() {
                        private val input = object : InputStream() {
                            override fun read(): Int {
                                readers[index].complete(Unit)
                                check(stopped.await(5, TimeUnit.SECONDS))
                                return -1
                            }
                        }
                        override fun getInputStream() = input
                        override fun getOutputStream() = ByteArrayOutputStream()
                        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
                        override fun waitFor(): Int { stopped.await(); return 0 }
                        override fun exitValue(): Int = if (stopped.count == 0L) 0 else throw IllegalThreadStateException()
                        override fun destroy() { stopped.countDown(); destroyed[index].complete(Unit) }
                    }
                }
            }
        }
        withTimeout(5_000) { readers.forEach { it.await() } }
        calls.forEach { assertTrue(withTimeout(2_000) { it.await() }.timedOut) }
        withTimeout(5_000) { destroyed.forEach { it.await() } }
        // A retry must make real forward progress after both read workers were blocked.
        withTimeout(5_000) {
            while (true) {
                val result = runCatching { TerminalSignalRunner.run(1_000, "fixed-cleanup") { exitedProcess() } }
                if (result.getOrNull()?.successful == true) break
                delay(10)
            }
        }
    }

    @Test(timeout = 15000) fun blockedRecyclersKeepTheirProcessSlotsUntilCleanupCompletes() = runBlocking {
        val release = CountDownLatch(1)
        val destroying = List(2) { CompletableDeferred<Unit>() }
        val completed = List(2) { CompletableDeferred<Unit>() }
        val calls = List(2) { index ->
            async {
                TerminalSignalRunner.run(250, "fixed-cleanup") {
                    exitedProcess {
                        destroying[index].complete(Unit)
                        check(release.await(5, TimeUnit.SECONDS))
                        completed[index].complete(Unit)
                    }
                }
            }
        }
        try {
            withTimeout(5_000) { destroying.forEach { it.await() } }
            calls.forEach { assertTrue(withTimeout(2_000) { it.await() }.timedOut) }
            var launches = 0
            repeat(10) {
                assertTrue(runCatching {
                    TerminalSignalRunner.run(100, "must-not-launch") { launches++; exitedProcess() }
                }.isFailure)
            }
            assertEquals(0, launches)
        } finally {
            release.countDown()
        }
        withTimeout(5_000) { completed.forEach { it.await() } }
    }

    private fun exitedProcess(onDestroy: () -> Unit = {}): Process = object : Process() {
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() = onDestroy()
    }

    private fun shell(privilege: TerminalPrivilege) = ProcessTerminalShell(privilege.process, privilege.type,
        { _, signal, timeout -> if (signal == "KILL") privilege.terminate(timeout) else privilege.interrupt(timeout) },
        protocol = TerminalProtocol(token), launchCommand = ":", privilege = privilege)

    private inner class RunningProcess(
        ready: Boolean = true,
        private val onWrite: RunningProcess.(String) -> Unit = {}
    ) : Process() {
        val destroyCalls = AtomicInteger()
        val streamCloses = AtomicInteger()
        val bootstrapWritten = CompletableDeferred<Unit>()
        val commandWritten = CompletableDeferred<Unit>()
        private val bytes = LinkedBlockingQueue<Int>()
        val destroyed = CountDownLatch(1)
        private val stdin = object : ByteArrayOutputStream() {
            @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
                super.write(b, off, len)
                val text = b.copyOfRange(off, off + len).toString(Charsets.UTF_8)
                if (text.contains("READY:")) bootstrapWritten.complete(Unit)
                if (text.contains("sleep forever")) commandWritten.complete(Unit)
                onWrite(text)
            }
            override fun close() { streamCloses.incrementAndGet() }
        }
        private val stdout = object : InputStream() {
            override fun read(): Int = bytes.take()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val first = read()
                if (first < 0) return -1
                b[off] = first.toByte()
                var count = 1
                while (count < len) {
                    val next = bytes.poll() ?: break
                    if (next < 0) { bytes.offer(-1); break }
                    b[off + count++] = next.toByte()
                }
                return count
            }
            override fun close() { streamCloses.incrementAndGet(); bytes.offer(-1) }
        }
        init { if (ready) ready() }
        fun ready() = record("READY:1234:1234:1234:9876:0")
        fun record(payload: String) {
            "\u001eNEZHA_$token:$payload\u001f\n".toByteArray().forEach { bytes.offer(it.toInt() and 255) }
        }
        fun written(): String = synchronized(stdin) { stdin.toString(Charsets.UTF_8.name()) }
        override fun getInputStream() = stdout
        override fun getOutputStream() = stdin
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun exitValue(): Int = if (destroyed.count == 0L) 0 else throw IllegalThreadStateException("running")
        override fun waitFor() = exitValue()
        override fun destroy() { destroyCalls.incrementAndGet(); destroyed.countDown(); bytes.offer(-1) }
    }
}
