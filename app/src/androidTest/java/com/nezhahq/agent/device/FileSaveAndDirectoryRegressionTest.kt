package com.nezhahq.agent.device

import android.content.ContextWrapper
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.protobuf.ByteString
import com.nezhahq.agent.executor.FileManager
import com.nezhahq.agent.executor.PrivilegedFileShell
import com.nezhahq.agent.executor.UploadTargetWriter
import com.nezhahq.agent.executor.privilegedSaveScript
import com.nezhahq.agent.executor.replaceFile
import com.nezhahq.agent.executor.atomicFileCommitCommand
import com.nezhahq.agent.executor.canonicalFileTargetCommand
import com.nezhahq.agent.executor.directoryListCommand
import com.nezhahq.agent.util.ShellCommandResult
import com.nezhahq.agent.util.executeIsolatedShellCommand
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import proto.Nezha.IOStreamData

@RunWith(AndroidJUnit4::class)
class FileSaveAndDirectoryRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun appPrivatePathCanonicalizationIsAvailableToTheShell() = runBlocking {
        val directory = newDirectory()
        val target = File(directory, "canonical-target.bin").apply { writeText("old") }
        try {
            val result = shell("target='${target.path}'; ${canonicalFileTargetCommand(deviceApplication.applicationInfo.sourceDir)}", 5_000)
            assertTrue("requested=${target.path}; canonical=${target.canonicalPath}; exit=${result.exitCode}; ${result.output}", result.successful)
            assertEquals(target.canonicalPath, result.output)
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun ordinaryAndShellAtomicSavesPreserveExistingAndDanglingSymlinksWithTrailingNewlines() = runBlocking {
        val directory = newDirectory()
        val payload = File(directory, "source").apply { writeText("replacement") }
        val apk = deviceApplication.applicationInfo.sourceDir
        try {
            for (shellMode in listOf(false, true)) for (existing in listOf(true, false)) for (absolute in listOf(false, true)) {
                val target = File(directory, "target-$shellMode-$existing-$absolute '中文\n")
                if (existing) target.writeText("original")
                val link = File(directory, "link-$shellMode-$existing-$absolute")
                val destination = if (absolute) target.path else target.name
                Os.symlink(destination, link.path)
                val canonicalBefore = shell("target='${link.path}'; ${canonicalFileTargetCommand(apk)}", 5_000)
                val scenario = "shell=$shellMode; existing=$existing; absolute=$absolute; helperExit=${canonicalBefore.exitCode}; " +
                    "resolved=${canonicalBefore.output.replace("\n", "\\n")}; " +
                    "expected=${File(directory.canonicalFile, target.name).path.replace("\n", "\\n")}"
                assertTrue(scenario, canonicalBefore.successful)
                assertEquals(scenario, File(directory.canonicalFile, target.name).path, canonicalBefore.output)
                if (shellMode) {
                    val result = shell(privilegedSaveScript(link.path, payload.length(),
                        atomicFileCommitCommand(apk), canonicalFileTargetCommand(apk)), 10_000, payload)
                    assertTrue("$scenario; saveExit=${result.exitCode}: ${result.output}", result.successful)
                } else replaceFile(payload, link)
                assertTrue("$scenario; symbolic link was replaced", OsConstants.S_ISLNK(Os.lstat(link.path).st_mode))
                assertEquals("replacement", target.readText())
                assertEquals(destination, Os.readlink(link.path))
                assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-upload-") })
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun ordinaryAndShellSavesCreateNewNestedDirectories() = runBlocking {
        val directory = newDirectory()
        try {
            for (shellMode in listOf(false, true)) {
                val target = File(directory, "nested-$shellMode/one/two/target")
                val parent = checkNotNull(target.parentFile)
                assertFalse(parent.exists())
                val header = byteArrayOf(2) + ByteBuffer.allocate(8).putLong(3).array() + target.path.toByteArray()
                val result = exchange(directory, listOf(header, "new".toByteArray()), shellMode)
                assertEquals("shell=$shellMode", "NZUP", result.toString(Charsets.UTF_8))
                assertEquals("new", target.readText())
                assertEquals(listOf(target), parent.listFiles()!!.toList())
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun missingSymlinkDestinationParentsAndCyclesCannotBeReplaced() = runBlocking {
        val directory = newDirectory()
        val payload = File(directory, "source").apply { writeText("replacement") }
        val apk = deviceApplication.applicationInfo.sourceDir
        try {
            for (shellMode in listOf(false, true)) for (cycle in listOf(false, true)) {
                val link = File(directory, "link-$shellMode-$cycle")
                val destination = if (cycle) link.name else "missing-$shellMode/target"
                Os.symlink(destination, link.path)
                if (shellMode) {
                    val result = shell(privilegedSaveScript(link.path, payload.length(),
                        atomicFileCommitCommand(apk), canonicalFileTargetCommand(apk)), 10_000, payload)
                    assertEquals("cycle=$cycle: ${result.output}", 74, result.exitCode)
                } else assertTrue(runCatching { replaceFile(payload, link) }.isFailure)
                assertTrue(OsConstants.S_ISLNK(Os.lstat(link.path).st_mode))
                assertEquals(destination, Os.readlink(link.path))
                assertFalse(File(directory, "missing-$shellMode").exists())
                assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-upload-") })
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun missingParentBeforeDotDotCannotOverwriteTheFoldedTarget() = runBlocking {
        val directory = newDirectory()
        val payload = File(directory, "source").apply { writeText("replacement") }
        val apk = deviceApplication.applicationInfo.sourceDir
        val outcomes = mutableListOf<String>()
        var protected = true
        try {
            for (shellMode in listOf(false, true)) {
                val target = File(directory, "target-$shellMode").apply { writeText("original") }
                val link = File(directory, "link-$shellMode")
                val missing = File(directory, "missing-$shellMode")
                val destination = "${missing.name}/../${target.name}"
                Os.symlink(destination, link.path)
                val canonical = shell("target='${link.path}'; ${canonicalFileTargetCommand(apk)}", 5_000)
                val success = if (shellMode) {
                    shell(privilegedSaveScript(link.path, payload.length(), atomicFileCommitCommand(apk),
                        canonicalFileTargetCommand(apk)), 10_000, payload).successful
                } else runCatching { replaceFile(payload, link) }.isSuccess
                val content = target.readText()
                val linkPreserved = OsConstants.S_ISLNK(Os.lstat(link.path).st_mode) && Os.readlink(link.path) == destination
                outcomes += "shell=$shellMode; canonicalExit=${canonical.exitCode}; canonical=${canonical.output}; " +
                    "saveSuccess=$success; foldedTarget=$content; linkPreserved=$linkPreserved; missingExists=${missing.exists()}"
                protected = protected && !success && content == "original" && linkPreserved && !missing.exists()
            }
            assertTrue(outcomes.joinToString("\n"), protected)
            assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-upload-") })
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun failedCanonicalizationWithPartialOutputCannotReplaceTheTarget() = runBlocking {
        val directory = newDirectory()
        val payload = File(directory, "source").apply { writeText("replacement") }
        val target = File(directory, "target").apply { writeText("original") }
        try {
            val result = shell(privilegedSaveScript(target.path, payload.length(),
                atomicFileCommitCommand(deviceApplication.applicationInfo.sourceDir),
                "printf '/partial-canonical-output'; false"), 10_000, payload)
            assertEquals(74, result.exitCode)
            assertFalse(result.successful)
            assertEquals("original", target.readText())
            assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-upload-") })
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun realShellExitStatusAndTimeoutAreReportedOnEverySupportedApi() = runBlocking {
        val empty = shell("true", 5_000)
        assertTrue(empty.successful)
        assertEquals("", empty.output)
        val failed = shell("printf synthetic; exit 7", 5_000)
        assertFalse(failed.successful)
        assertEquals(7, failed.exitCode)
        assertEquals("synthetic", failed.output)
        assertTrue(withTimeout(5_000) { shell("while :; do :; done", 150) }.timedOut)
    }

    @Test fun ordinaryAndShellAtomicSavesPreserveExistingAttributes() = runBlocking {
        val directory = newDirectory()
        try {
            for (shellMode in listOf(false, true)) {
                // Existing 0600 and 07755 targets. A replacement inherits only the old rwx bits.
                for (mode in listOf(0x180, 0xfed)) {
                    val target = File(directory, "target-$shellMode-$mode.bin").apply { writeText("old") }
                    Os.chmod(target.path, mode)
                    val before = Os.stat(target.path)
                    assertEquals(mode, before.st_mode and 0xfff)
                    val contextBefore = fileContext(target)
                    val header = byteArrayOf(2) + ByteBuffer.allocate(8).putLong(3).array() + target.path.toByteArray()
                    val result = exchange(directory, listOf(header, "new".toByteArray()), shellMode)
                    assertEquals(result.toString(Charsets.UTF_8), "NZUP", result.toString(Charsets.UTF_8))
                    assertEquals("new", target.readText())
                    val after = Os.stat(target.path)
                    assertNotEquals(before.st_ino, after.st_ino)
                    assertEquals(mode and 0x1ff, after.st_mode and 0xfff)
                    assertEquals(before.st_uid, after.st_uid)
                    assertEquals(before.st_gid, after.st_gid)
                    assertEquals(contextBefore, fileContext(target))
                }
                val fresh = File(directory, "fresh-$shellMode.bin")
                val freshHeader = byteArrayOf(2) + ByteBuffer.allocate(8).putLong(3).array() + fresh.path.toByteArray()
                val freshResult = exchange(directory, listOf(freshHeader, "new".toByteArray()), shellMode)
                assertEquals("NZUP", freshResult.toString(Charsets.UTF_8))
                assertEquals(384, Os.stat(fresh.path).st_mode and 511)
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun binaryStdinIsNotExecutedAndIncompleteInputLeavesOldTargetIntact() = runBlocking {
        val directory = newDirectory()
        val payload = File(directory, "private-source").apply {
            writeBytes(ByteArray(131_073) { (it % 256).toByte() })
        }
        val target = File(directory, "target '中文.bin").apply { writeText("original") }
        try {
            val timeout = withTimeout(5_000) { shell("{ while :; do :; done; }", 150, payload) }
            assertTrue(timeout.timedOut)
            val failed = shell(privilegedSaveScript(target.path, payload.length() + 1, atomicFileCommitCommand(deviceApplication.applicationInfo.sourceDir),
                canonicalFileTargetCommand(deviceApplication.applicationInfo.sourceDir)), 10_000, payload)
            assertEquals(75, failed.exitCode)
            assertFalse(failed.successful)
            assertEquals("original", target.readText())
            assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-upload-") })
            val success = shell(privilegedSaveScript(target.path, payload.length(), atomicFileCommitCommand(deviceApplication.applicationInfo.sourceDir),
                canonicalFileTargetCommand(deviceApplication.applicationInfo.sourceDir)), 10_000, payload)
            assertTrue("exit=${success.exitCode}: ${success.output}", success.successful)
            assertArrayEquals(payload.readBytes(), target.readBytes())
            assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-upload-") })
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun emptyDirectoryIsReturnedByBothJavaAndRealShellPaths() = runBlocking {
        val directory = newDirectory()
        val empty = File(directory, "empty").apply { check(mkdir()) }
        try {
            for (shellMode in listOf(false, true)) {
                val response = exchange(directory, listOf(byteArrayOf(0) + empty.path.toByteArray()), shellMode)
                assertEquals("NZFN", response.copyOfRange(0, 4).toString(Charsets.UTF_8))
                val length = ByteBuffer.wrap(response, 4, 4).int
                assertEquals(empty.path + "/", response.copyOfRange(8, 8 + length).toString(Charsets.UTF_8))
                assertEquals(8 + length, response.size)
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun realShellDirectoryProtocolPreservesWhitespaceAndNewlines() = runBlocking {
        val directory = newDirectory()
        val listed = File(directory, "listed").apply { check(mkdir()) }
        val names = mapOf("   " to 0, "line\nbreak\r" to 1, ".hidden" to 0)
        try {
            for ((name, kind) in names) {
                val entry = File(listed, name)
                assertTrue(if (kind == 1) entry.mkdir() else entry.createNewFile())
            }
            val command = directoryListCommand(deviceApplication.applicationInfo.sourceDir, listed.path)
            val raw = shell(command, 5_000)
            assertTrue("exit=${raw.exitCode}: ${raw.output}", raw.successful)
            assertTrue(raw.output.endsWith('\u0000'))
            assertEquals(names.map { (name, kind) -> "$kind$name" }.toSet(), raw.output.dropLast(1).split('\u0000').toSet())

            val bytes = exchange(directory, listOf(byteArrayOf(0) + listed.path.toByteArray()), shellMode = true)
            val response = ByteBuffer.wrap(bytes, 4, bytes.size - 4)
            val pathSize = response.int
            response.position(response.position() + pathSize)
            val decoded = mutableMapOf<String, Int>()
            while (response.hasRemaining()) {
                val kind = response.get().toInt()
                val name = ByteArray(response.get().toInt() and 0xff).also { response.get(it) }
                decoded[name.toString(Charsets.UTF_8)] = kind
            }
            assertEquals(names, decoded)
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun directoryCreatedAtCommitCannotProduceUploadSuccess() = runBlocking {
        val directory = newDirectory()
        try {
            for (shellMode in listOf(false, true)) {
                val target = File(directory, "target-$shellMode.bin")
                val header = byteArrayOf(2) + ByteBuffer.allocate(8).putLong(3).array() + target.path.toByteArray()
                val response = exchange(directory, listOf(header, "new".toByteArray()), shellMode, commitRace = true)
                assertTrue(response.toString(Charsets.UTF_8), response.toString(Charsets.UTF_8).startsWith("NERR"))
                assertTrue(target.isDirectory)
                assertTrue(target.listFiles()!!.isEmpty())
                assertTrue(directory.listFiles()!!.none { it.name.startsWith(".nezha-upload-") })
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    private fun newDirectory() = File(deviceApplication.cacheDir, "file-semantics-${UUID.randomUUID()}").apply { check(mkdir()) }

    private suspend fun fileContext(file: File): String {
        val result = shell("/system/bin/toybox ls -Zd '${file.path}'", 5_000)
        assertTrue(result.successful)
        return result.output.substringBefore(' ')
    }

    private suspend fun shell(command: String, timeout: Long, input: File? = null): ShellCommandResult {
        val process = ProcessBuilder("sh").redirectErrorStream(true).start()
        val closed = AtomicBoolean()
        val close = {
            if (closed.compareAndSet(false, true)) {
                process.destroy()
                listOf(process.outputStream, process.inputStream, process.errorStream).forEach { runCatching { it.close() } }
            }
            Unit
        }
        return try { executeIsolatedShellCommand(process, command, timeout, close, input = input) }
        finally {
            close()
            awaitCondition("isolated shell exited", 5_000) {
                try { process.exitValue(); true } catch (_: IllegalThreadStateException) { false }
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun exchange(directory: File, frames: List<ByteArray>, shellMode: Boolean, commitRace: Boolean = false): ByteArray {
        val cache = File(directory, "cache-${UUID.randomUUID()}").apply { check(mkdir()) }
        val context = object : ContextWrapper(deviceApplication) { override fun getCacheDir() = cache }
        val output = mutableListOf<ByteArray>()
        val adapter = object : PrivilegedFileShell {
            override fun isAuthorized() = shellMode
            override fun canonicalTargetCommand(): String = canonicalFileTargetCommand(deviceApplication.applicationInfo.sourceDir)
            override fun directoryListCommand(path: String) =
                directoryListCommand(deviceApplication.applicationInfo.sourceDir, path)
            override fun atomicCommitCommand(): String {
                val commit = atomicFileCommitCommand(deviceApplication.applicationInfo.sourceDir)
                return if (commitRace) "mkdir \"\$target\" && $commit" else commit
            }
            override suspend fun run(command: String, timeoutMillis: Long, input: File?): ShellCommandResult {
                return shell(command, timeoutMillis, input)
            }
            override fun openFile(path: String): InputStream? = error("Unexpected download")
        }
        val writer = if (shellMode) UploadTargetWriter(adapter) { _, _ -> throw IOException("exercise shell") }
            else if (commitRace) UploadTargetWriter(adapter) { source, target ->
                replaceFile(source, target, rename = { staging, destination ->
                    check(destination.mkdir())
                    staging.renameTo(destination)
                })
            }
            else UploadTargetWriter(adapter)
        val manager = FileManager(context, "device-file-semantics", { outgoing -> channelFlow {
            val complete = CompletableDeferred<Unit>()
            val reader = launch { outgoing.collect {
                if (!it.data.isEmpty) {
                    output += it.data.toByteArray()
                    if (output.size == 2) complete.complete(Unit)
                }
            } }
            try {
                frames.forEach { send(IOStreamData.newBuilder().setData(ByteString.copyFrom(it)).build()) }
                withTimeout(10_000) { complete.await() }
            } finally { reader.cancel() }
        } }, shell = adapter, uploads = writer)
        withTimeout(15_000) { manager.run() }
        assertEquals(2, output.size)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
        return output[1]
    }
}
