package com.nezhahq.agent.device

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nezhahq.agent.core.model.RemoteCapabilities
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.executor.TaskExecutor
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import proto.Nezha.Task

@RunWith(AndroidJUnit4::class)
class TaskCommandGroupRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun timeoutRetainsMergedOutputAndReapsTheWriterAfterItsShellExited() = runBlocking {
        val marker = File.createTempFile("task4-timeout-", ".pid", deviceApplication.cacheDir)
        val running = async(Dispatchers.IO) { execute(holder(marker), 6_000) }
        try {
            val child = waitForWriter(marker)
            val result = withTimeout(10_000) { running.await() }
            assertFalse(result.successful)
            assertTrue(result.data, result.data.contains("timed out"))
            assertTrue(result.data, result.data.endsWith("first 中文\nfrom stderr\n"))
            assertTrue("delay=${result.delay}", result.delay in 6f..12f)
            awaitExit(child)
        } finally {
            running.cancelAndJoin()
            marker.delete()
        }
    }

    @Test fun cancellationReapsOnlyTheSelectedGroup() = runBlocking {
        val first = File.createTempFile("task4-first-", ".pid", deviceApplication.cacheDir)
        val second = File.createTempFile("task4-second-", ".pid", deviceApplication.cacheDir)
        val selected = async(Dispatchers.IO) { execute(holder(first), 30_000) }
        val other = async(Dispatchers.IO) { execute(holder(second), 30_000) }
        try {
            val victim = waitForWriter(first)
            val survivor = waitForWriter(second)
            assertNotEquals(victim.group, survivor.group)
            withTimeout(4_000) { selected.cancelAndJoin() }
            awaitExit(victim)
            assertTrue(other.isActive)
            Os.kill(survivor.pid, 0)
            Os.kill(-survivor.group, 0)
            withTimeout(4_000) { other.cancelAndJoin() }
            awaitExit(survivor)
        } finally {
            selected.cancelAndJoin()
            other.cancelAndJoin()
            first.delete()
            second.delete()
        }
    }

    @Test fun normalAndNonzeroExitKeepShellStatusAndMergedOutput() = runBlocking {
        for (code in listOf(0, 7)) {
            val result = execute("printf 'out|'; printf 'err' >&2; exit $code", 8_000)
            assertEquals(code == 0, result.successful)
            assertEquals("out|err", result.data)
            assertTrue(result.delay > 0f)
        }
    }

    @Test fun returningShellStatusWaitsForBackgroundChildWithRedirectedOutputToBeReaped() = runBlocking {
        val marker = File.createTempFile("task4-redirected-", ".stat", deviceApplication.cacheDir)
        try {
            for (code in listOf(0, 7)) {
                // Marshmallow mksh runs its sleep builtin with the original output saved on
                // extra descriptors. Use an external executable to actually release both pipes.
                val command = "/system/bin/toybox sleep 45 >/dev/null 2>&1 & child=\$!; " +
                    "cat /proc/\$child/stat > '${marker.path}' || exit 2; printf 'done'; exit $code"
                val result = execute(command, 10_000)
                assertEquals("done", result.data)
                assertEquals(code == 0, result.successful)
                val childStat = marker.readText()
                val pid = childStat.substringBefore(' ').toInt()
                val fields = childStat.substringAfterLast(") ").split(' ')
                val group = fields[2].toInt()
                assertTrue(group > 1)
                assertEquals(group, fields[3].toInt())
                assertFalse("background child still present", File("/proc/$pid").exists())
                try {
                    Os.kill(-group, 0)
                    fail("command group still present after reporting shell status")
                } catch (failure: ErrnoException) {
                    assertEquals(OsConstants.ESRCH, failure.errno)
                }
            }
        } finally {
            marker.delete()
        }
    }

    private suspend fun execute(command: String, timeout: Long) = TaskExecutor.executeTask(
        Task.newBuilder().setType(TaskTypes.COMMAND).setId(4).setData(command).build(),
        RemoteCapabilities(shellEnabled = true), deviceApplication.applicationInfo.sourceDir,
        commandTimeoutMillis = timeout
    )

    // The command shell is deliberately gone while its background child still owns the pipe.
    private fun holder(marker: File) = "printf 'first 中文\\n'; printf 'from stderr\\n' >&2; " +
        "sleep 45 & printf '%d %d\\n' \"\$\$\" \"\$!\" > '${marker.path}'; exit 7"

    private data class Writer(val pid: Int, val group: Int)

    private fun waitForWriter(marker: File): Writer {
        awaitCondition("command shell exited with an active background writer", 10_000) {
            val fields = marker.readText().trim().split(' ')
            fields.size == 2 && fields[0].toIntOrNull()?.let { !File("/proc/$it").exists() } == true
        }
        val pid = marker.readText().trim().substringAfter(' ').toInt()
        assertEquals(Os.getuid(), Os.stat("/proc/$pid").st_uid)
        val stat = File("/proc/$pid/stat").readText().substringAfterLast(") ").trim().split(' ')
        val group = stat[2].toInt()
        assertTrue(group > 1)
        assertEquals(group, stat[3].toInt())
        return Writer(pid, group)
    }

    private fun awaitExit(child: Writer) = awaitCondition("background writer and process group reaped", 5_000) {
        if (File("/proc/${child.pid}").exists()) return@awaitCondition false
        try { Os.kill(-child.group, 0); false }
        catch (e: ErrnoException) { if (e.errno != OsConstants.ESRCH) throw e; true }
    }
}
