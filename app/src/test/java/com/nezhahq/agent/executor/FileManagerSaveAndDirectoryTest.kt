package com.nezhahq.agent.executor

import android.content.ContextWrapper
import com.google.protobuf.ByteString
import com.nezhahq.agent.SilentLoggerRule
import com.nezhahq.agent.util.ShellCommandResult
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import proto.Nezha.IOStreamData

class FileManagerSaveAndDirectoryTest {
    @get:Rule val logger = SilentLoggerRule()
    @get:Rule val temporary = TemporaryFolder()

    @Test fun sameLengthOldFileCannotTurnAFailedSaveIntoSuccess() = runBlocking {
        val target = temporary.newFile().apply { writeText("old") }
        val response = upload(target, ShellCommandResult("sensitive shell detail", 72, outputComplete = true))
        assertError(response, "写入临时文件失败")
        assertEquals("old", target.readText())
        assertFalse(logger.messages.any { "sensitive shell detail" in it })
        assertFalse(response.toString(Charsets.UTF_8).contains("sensitive shell detail"))
    }

    @Test fun metadataOrReplaceFailureNeverEmitsCompletion() = runBlocking {
        val target = temporary.newFile().apply { writeText("old") }
        for (exit in listOf(73, 76)) {
            assertError(upload(target, ShellCommandResult(exitCode = exit, outputComplete = true)), "文件保存失败")
            assertEquals("old", target.readText())
        }
    }

    @Test fun timeoutAndIncompleteInputOrOutputRejectSuccess() = runBlocking {
        val target = temporary.newFile().apply { writeText("old") }
        for (result in listOf(
            ShellCommandResult(),
            ShellCommandResult(exitCode = 0, timedOut = true, outputComplete = true),
            ShellCommandResult(exitCode = 0, outputComplete = false),
            ShellCommandResult(exitCode = 0, outputComplete = true, truncated = true),
            ShellCommandResult(exitCode = 0, outputComplete = true, inputDelivered = false),
            ShellCommandResult(exitCode = 75, outputComplete = true)
        )) assertError(upload(target, result), "文件保存失败")
        assertEquals("old", target.readText())
    }

    @Test fun completeStagedInputIsDeliveredToThePrivilegedWriter() = runBlocking {
        val target = temporary.newFile()
        val result = upload(target, ShellCommandResult(exitCode = 0, outputComplete = true)) { input ->
            assertEquals("new", input.readText())
            target.writeBytes(input.readBytes())
        }
        assertArrayEquals("NZUP".toByteArray(), result)
        assertEquals("new", target.readText())
    }

    @Test fun emptyJavaAndShellDirectoriesRetainTheirPath() = runBlocking {
        val directory = temporary.newFolder("empty")
        assertEmptyDirectory(exchange(listOf(directoryRequest(directory.path))), directory.path)
        val path = File(temporary.root, "shell-only").path
        val shell = fakeShell { _, _, _ -> ShellCommandResult(exitCode = 0, outputComplete = true) }
        assertEmptyDirectory(exchange(listOf(directoryRequest(path)), shell), path)
    }

    @Test fun truncatedOrFailedShellListingIsNotAnEmptySuccess() = runBlocking {
        val path = File(temporary.root, "inaccessible").path
        for (result in listOf(
            ShellCommandResult(exitCode = 1, outputComplete = true),
            ShellCommandResult(exitCode = 0, outputComplete = true, truncated = true),
            ShellCommandResult("0missing-delimiter", exitCode = 0, outputComplete = true)
        )) {
            val shell = fakeShell { _, _, _ -> result }
            val response = exchange(listOf(directoryRequest(path)), shell).toString(Charsets.UTF_8)
            assertTrue(response, response.startsWith("NERR") || !response.contains(path))
        }
    }

    @Test fun privilegedListingPreservesWhitespaceAndNewlinesInNames() = runBlocking {
        val path = File(temporary.root, "privileged").path
        val names = listOf(0 to "   ", 1 to "line\nbreak\r", 0 to ".hidden")
        val output = names.joinToString("") { (type, name) -> "$type$name\u0000" }
        val shell = fakeShell { command, _, _ ->
            assertEquals("test-list $path", command)
            ShellCommandResult(output, exitCode = 0, outputComplete = true)
        }

        val response = ByteBuffer.wrap(exchange(listOf(directoryRequest(path)), shell))
        assertEquals("NZFN", ByteArray(4).also { response.get(it) }.toString(Charsets.UTF_8))
        val directory = ByteArray(response.int).also { response.get(it) }.toString(Charsets.UTF_8)
        assertEquals("$path/", directory)
        for ((type, name) in names) {
            assertEquals(type, response.get().toInt())
            val bytes = ByteArray(response.get().toInt() and 0xff).also { response.get(it) }
            assertEquals(name, bytes.toString(Charsets.UTF_8))
        }
        assertFalse(response.hasRemaining())
    }

    private suspend fun upload(target: File, result: ShellCommandResult, onShell: (File) -> Unit = {}): ByteArray {
        val frames = listOf(byteArrayOf(2) + ByteBuffer.allocate(8).putLong(3).array() +
            target.path.toByteArray(), "new".toByteArray())
        val shell = fakeShell { _, _, input -> onShell(requireNotNull(input)); result }
        val writer = UploadTargetWriter(shell) { _, _ -> throw IOException("ordinary-copy denial") }
        return exchange(frames, shell, writer)
    }

    private fun fakeShell(run: suspend (String, Long, File?) -> ShellCommandResult) = object : PrivilegedFileShell {
        override fun isAuthorized() = true
        override fun atomicCommitCommand() = "test-commit"
        override fun canonicalTargetCommand() = "test-canonical"
        override fun directoryListCommand(path: String) = "test-list $path"
        override suspend fun run(command: String, timeoutMillis: Long, input: File?) = run(command, timeoutMillis, input)
        override fun openOutput(command: String): InputStream? = error("Unexpected download")
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun exchange(
        frames: List<ByteArray>,
        shell: PrivilegedFileShell = NoPrivilegedFileShell,
        writer: UploadTargetWriter = hostUploadWriter(shell)
    ): ByteArray {
        val cache = temporary.newFolder()
        val output = mutableListOf<ByteArray>()
        val context = object : ContextWrapper(null) { override fun getCacheDir() = cache }
        val manager = FileManager(context, "file-regression", { outgoing -> channelFlow {
            val complete = CompletableDeferred<Unit>()
            val reader = launch { outgoing.collect {
                if (!it.data.isEmpty) {
                    output += it.data.toByteArray()
                    if (output.size == 2) complete.complete(Unit)
                }
            } }
            try {
                frames.forEach { send(IOStreamData.newBuilder().setData(ByteString.copyFrom(it)).build()) }
                withTimeout(5_000) { complete.await() }
            } finally { reader.cancel() }
        } }, shell = shell, uploads = writer)
        withTimeout(5_000) { manager.run() }
        assertEquals(2, output.size)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
        return output[1]
    }

    private fun directoryRequest(path: String) = byteArrayOf(0) + path.toByteArray()
    private fun assertError(response: ByteArray, reason: String) {
        val text = response.toString(Charsets.UTF_8)
        assertTrue(text, text.startsWith("NERR"))
        assertTrue(text, reason in text)
    }
    private fun assertEmptyDirectory(response: ByteArray, path: String) {
        assertEquals("NZFN", response.copyOfRange(0, 4).toString(Charsets.UTF_8))
        val pathSize = ByteBuffer.wrap(response, 4, 4).int
        assertEquals(path.trimEnd('/') + "/", response.copyOfRange(8, 8 + pathSize).toString(Charsets.UTF_8))
        assertEquals(8 + pathSize, response.size)
    }
}
