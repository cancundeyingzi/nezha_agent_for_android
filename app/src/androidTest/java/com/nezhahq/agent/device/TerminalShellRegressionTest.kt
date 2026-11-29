package com.nezhahq.agent.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nezhahq.agent.executor.ProcessTerminalShell
import com.nezhahq.agent.executor.TerminalShell
import com.nezhahq.agent.executor.TerminalSessionOwner
import com.nezhahq.agent.executor.TerminalShutdownPendingException
import com.nezhahq.agent.executor.TerminalPrivilege
import com.nezhahq.agent.util.ShellCommandResult
import com.nezhahq.agent.executor.runOrdinaryTerminalSignal
import com.nezhahq.agent.executor.terminalLaunchCommand
import com.nezhahq.agent.executor.TerminalIdentity
import com.nezhahq.agent.executor.terminalSignalScript
import com.nezhahq.agent.executor.TERMINAL_SIGNAL_TIMEOUT_MS
import android.system.Os
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalShellRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun silentAndSlowCommandsPreserveDirectoryAndStatus() = runBlocking {
        fixture { shell, output ->
            assertEquals(0, withTimeout(5_000) { shell.execute("cd /system") })
            assertEquals(0, shell.execute("pwd"))
            assertTrue(output.text().contains("/system"))
            assertEquals(1, shell.execute("false"))
            assertEquals(0, shell.execute("printf 'previous=%s\\n' \"\$?\""))
            assertTrue(output.text().contains("previous=1"))
            coroutineScope {
                val running = async(Dispatchers.IO) { shell.execute("printf 'first\\n'; sleep 0.4; printf 'last 中文\\n'") }
                awaitCondition("first output") { output.text().contains("first") }
                delay(100)
                assertFalse("silence is not completion", running.isCompleted)
                assertEquals(0, withTimeout(5_000) { running.await() })
                assertTrue(output.text().contains("last 中文"))
            }
        }
    }

    @Test fun interruptStopsForegroundChildrenAndBuiltinLoopsWithoutClosingShell() = runBlocking {
        fixture { shell, output ->
            coroutineScope {
                val running = async(Dispatchers.IO) {
                    shell.execute("sh -c 'printf \"child=%s\\n\" \"\$\$\"; exec sleep 100'; echo must-not-run")
                }
                awaitCondition("foreground child started") { output.text().contains("child=") }
                val pid = Regex("child=(\\d+)").find(output.text())!!.groupValues[1].toInt()
                assertTrue(shell.interrupt())
                assertEquals(130, withTimeout(5_000) { running.await() })
                awaitCondition("foreground child exited") { !File("/proc/$pid").exists() }
                assertFalse(output.text().contains("must-not-run"))
                val loop = async(Dispatchers.IO) { shell.execute("echo builtin-loop; while :; do :; done") }
                awaitCondition("builtin loop started") { output.text().contains("builtin-loop") }
                assertTrue(shell.interrupt())
                assertEquals(130, withTimeout(5_000) { loop.await() })
                assertFalse(shell.interrupt())
                assertEquals(0, shell.execute("echo alive"))
                assertTrue(output.text().contains("alive"))
            }
        }
    }

    @Test fun positionalParametersRemainSessionStateAcrossCommands() = runBlocking {
        fixture { shell, output ->
            assertEquals(0, shell.execute("set -- hello '世界'"))
            assertEquals(0, shell.execute("printf 'ARGS=%s|%s|%s\\n' \"\$#\" \"\$1\" \"\$2\""))
            assertTrue(output.text(), output.text().contains("ARGS=2|hello|世界"))
            assertEquals(0, shell.execute("shift"))
            assertEquals(0, shell.execute("printf 'SHIFTED=%s|%s\\n' \"\$#\" \"\$*\""))
            assertTrue(output.text(), output.text().contains("SHIFTED=1|世界"))
            assertEquals(1, shell.execute("false"))
            assertEquals(0, shell.execute("printf 'STATUS=%s\\n' \"\$?\""))
            assertTrue(output.text().contains("STATUS=1"))
        }
    }

    @Test fun persistentStdoutAndStderrRedirectionCannotCaptureControlFrames() = runBlocking {
        val directory = File(deviceApplication.cacheDir, "terminal-redirection-${UUID.randomUUID()}").apply { check(mkdir()) }
        val stdout = File(directory, "stdout")
        val stderr = File(directory, "stderr")
        try {
            fixture { shell, output ->
                assertEquals(0, shell.execute("exec 9>&1; exec > '${stdout.path}'"))
                assertEquals(0, shell.execute("printf hidden"))
                assertEquals(0, shell.execute("exec 7>&2; exec 2> '${stderr.path}'"))
                assertEquals(0, shell.execute("printf error >&2; printf continued"))
                assertEquals(0, shell.execute("exec >&9 2>&7"))
                assertEquals(0, shell.execute("echo restored"))
                assertEquals("hiddencontinued", stdout.readText())
                assertEquals("error", stderr.readText())
                assertTrue(output.text().contains("restored"))
                assertFalse(output.text().contains("hidden"))
                assertFalse(stdout.readText().contains("DONE:"))
                assertFalse(stderr.readText().contains("DONE:"))
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun failedGatewayCleanupRetainsARealProcessUntilRecovery() = runBlocking {
        coroutineScope {
            val owner = TerminalSessionOwner(1)
            val process = ProcessBuilder("/system/bin/sh").directory(deviceApplication.filesDir).redirectErrorStream(true).start()
            val attempts = AtomicInteger()
            val backend = ProcessTerminalShell(process, "sh", { identity, name, timeout ->
                if (attempts.incrementAndGet() == 1) ShellCommandResult()
                else runOrdinaryTerminalSignal(terminalSignalScript(identity, name, deviceApplication.applicationInfo.sourceDir), timeout)
            }, launchCommand = terminalLaunchCommand(deviceApplication.applicationInfo.sourceDir))
            val shell = owner.open { backend }
            val output = Collections.synchronizedList(mutableListOf<ByteArray>())
            val reader = launch(Dispatchers.IO) {
                try { shell.run { output += it } } catch (_: Exception) { }
            }
            val command = async(Dispatchers.IO) {
                try { shell.execute("sh -c 'printf \"retained-child=%s\\n\" \"\$\$\"; exec sleep 100'") }
                catch (_: Exception) { -1 }
            }
            try {
                awaitCondition("retained child started") { output.text().contains("retained-child=") }
                val child = Regex("retained-child=(\\d+)").find(output.text())!!.groupValues[1].toInt()
                val failure = withTimeout(5_000) { runCatching { shell.close() }.exceptionOrNull() }
                assertTrue(failure is TerminalShutdownPendingException)
                assertEquals(1, owner.retainedCount)
                assertTrue(File("/proc/$child").exists())
                withTimeout(TERMINAL_SIGNAL_TIMEOUT_MS + 3_000) { owner.close() }
                withTimeout(5_000) { reader.cancelAndJoin(); command.await() }
                assertEquals(0, owner.retainedCount)
                assertEquals(2, attempts.get())
                awaitCondition("retained child cleaned after recovery") { !File("/proc/$child").exists() }
            } finally {
                owner.close()
                withTimeout(5_000) { reader.cancelAndJoin(); command.await() }
            }
        }
    }

    @Test fun revocationCleansTheCapturedRealGroupBeforeAReplacementTerminalStarts() = runBlocking {
        val owner = TerminalSessionOwner(1)
        val apk = deviceApplication.applicationInfo.sourceDir
        val process = ProcessBuilder("/system/bin/sh").directory(deviceApplication.filesDir).redirectErrorStream(true).start()
        val authorized = AtomicBoolean(true)
        val released = AtomicInteger()
        val privilege = TerminalPrivilege(process, "sh", Os.getuid(), authorized::get,
            { identity, signal, timeout -> runOrdinaryTerminalSignal(terminalSignalScript(identity, signal, apk), timeout) },
            { released.incrementAndGet() })
        val shell = owner.open {
            ProcessTerminalShell(process, "sh",
                { _, signal, timeout -> if (signal == "KILL") privilege.terminate(timeout) else privilege.interrupt(timeout) },
                launchCommand = terminalLaunchCommand(apk), privilege = privilege)
        }
        val output = Collections.synchronizedList(mutableListOf<ByteArray>())
        val reader = launch(Dispatchers.IO) { runCatching { shell.run { output += it } } }
        val command = async(Dispatchers.IO) {
            runCatching { shell.execute("printf 'revoked-session=%s\\n' \"\$\$\"; sh -c 'printf \"revoked-child=%s\\n\" \"\$\$\"; exec sleep 100'") }
        }
        try {
            withTimeout(20_000) {
                awaitCondition("revocable child started") { output.text().contains("revoked-child=") }
                val pid = Regex("revoked-session=(\\d+)").find(output.text())!!.groupValues[1].toInt()
                val child = Regex("revoked-child=(\\d+)").find(output.text())!!.groupValues[1].toInt()
                authorized.set(false)
                privilege.revoke().invoke()
                assertTrue(withTimeout(1_000) { runCatching { shell.execute("echo revoked-command") }.isFailure })
                awaitCondition("revoked terminal released") { owner.retainedCount == 0 }
                assertEquals(1, released.get())
                assertFalse(output.text().contains("revoked-command"))
                awaitCondition("revoked group exited") {
                    try { Os.kill(-pid, 0); false }
                    catch (failure: ErrnoException) { if (failure.errno != OsConstants.ESRCH) throw failure; true }
                }
                assertFalse(File("/proc/$child").exists())
                reader.cancelAndJoin()
                command.await()
                owner.close()
                fixture { replacement, replacementOutput ->
                    assertEquals(0, replacement.execute("echo replacement-ready"))
                    assertTrue(replacementOutput.text().contains("replacement-ready"))
                }
            }
        } finally {
            owner.close()
            withTimeout(5_000) { reader.cancelAndJoin(); command.await() }
        }
    }

    @Test fun aChangedGatewayUidCannotClaimOrSignalAnExistingSession() = runBlocking {
        fixture { shell, output ->
            assertEquals(0, shell.execute("printf 'session-pid=%s\\n' \"\$\$\""))
            val pid = Regex("session-pid=(\\d+)").find(output.text())!!.groupValues[1].toInt()
            val stat = File("/proc/$pid/stat").readText().substringAfterLast(") ").trim().split(Regex("\\s+"))
            val identity = TerminalIdentity(pid, stat[2].toInt(), stat[3].toInt(), stat[19].toLong(), Os.getuid() + 1)
            val rejected = runOrdinaryTerminalSignal(
                terminalSignalScript(identity, "KILL", deviceApplication.applicationInfo.sourceDir), TERMINAL_SIGNAL_TIMEOUT_MS
            )
            assertFalse(rejected.timedOut)
            assertEquals(1, rejected.exitCode)
            assertTrue(File("/proc/$pid").exists())
            assertEquals(0, shell.execute("echo gateway-identity-preserved"))
            assertTrue(output.text().contains("gateway-identity-preserved"))
        }
    }

    @Test fun closeReapsShellAndItsForegroundProcess() = runBlocking {
        fixture { shell, output ->
            coroutineScope {
                val running = async(Dispatchers.IO) {
                    try {
                        shell.execute("sh -c 'printf \"closing-child=%s\\n\" \"\$\$\"; exec sleep 100'")
                    } catch (_: CancellationException) { -1 }
                }
                awaitCondition("child started") { output.text().contains("closing-child=") }
                val pid = Regex("closing-child=(\\d+)").find(output.text())!!.groupValues[1].toInt()
                withTimeout(TERMINAL_SIGNAL_TIMEOUT_MS + 3_000) { shell.close() }
                awaitCondition("child reaped") { !File("/proc/$pid").exists() }
                withTimeout(5_000) { running.await() }
            }
        }
    }

    private suspend fun fixture(block: suspend (TerminalShell, MutableList<ByteArray>) -> Unit) = coroutineScope {
        val process = ProcessBuilder("/system/bin/sh").directory(deviceApplication.filesDir).redirectErrorStream(true).start()
        val shell = ProcessTerminalShell(process, "sh", { identity, name, timeout ->
            runOrdinaryTerminalSignal(terminalSignalScript(identity, name, deviceApplication.applicationInfo.sourceDir), timeout)
        },
            launchCommand = terminalLaunchCommand(deviceApplication.applicationInfo.sourceDir))
        val output = Collections.synchronizedList(mutableListOf<ByteArray>())
        val reader = launch(Dispatchers.IO) {
            try { shell.run { output += it } }
            catch (_: CancellationException) { }
            catch (_: java.io.IOException) { }
        }
        try { withTimeout(20_000) { block(shell, output) } }
        finally {
            shell.close()
            withTimeout(5_000) { reader.cancelAndJoin() }
            awaitCondition("shell process exited") {
                try { process.exitValue(); true } catch (_: IllegalThreadStateException) { false }
            }
        }
    }

    private fun MutableList<ByteArray>.text(): String = synchronized(this) {
        fold(ByteArray(0)) { total, bytes -> total + bytes }.toString(Charsets.UTF_8)
    }
}
