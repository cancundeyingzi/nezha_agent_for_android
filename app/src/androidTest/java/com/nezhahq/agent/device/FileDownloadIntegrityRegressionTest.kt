package com.nezhahq.agent.device

import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.protobuf.ByteString
import com.nezhahq.agent.executor.FileManager
import com.nezhahq.agent.executor.PrivilegedFileShell
import com.nezhahq.agent.executor.ShellDownloadSource
import com.nezhahq.agent.executor.downloadFileCommand
import com.nezhahq.agent.util.CommandInputStream
import com.nezhahq.agent.util.ShellCommandResult
import com.nezhahq.agent.util.openCommandInput
import java.io.File
import java.io.FileNotFoundException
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
class FileDownloadIntegrityRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun shellStderrAndFailedExitCannotCompleteADownload() = runBlocking {
        val target = File(deviceApplication.cacheDir, "download-${UUID.randomUUID()}").apply { writeText("abc") }
        try {
            val length = "printf \"\\000\\000\\000\\000\\000\\000\\000\\003\""
            for (readerCommand in listOf("$length; printf diagnostic >&2; exit 1", "$length; printf abc; exit 1")) {
                val process = ProcessBuilder("sh").redirectErrorStream(true).start()
                val closed = AtomicBoolean()
                val adapter = object : DownloadShell(true) {
                    override fun openFile(path: String): InputStream =
                        openCommandInput(process, "sh -c '$readerCommand'") {
                            if (closed.compareAndSet(false, true)) {
                                process.destroy()
                                listOf(process.outputStream, process.inputStream, process.errorStream)
                                    .forEach { runCatching { it.close() } }
                            }
                        }
                }
                val request = download(target)
                val output = exchange(adapter, listOf(request, request)) { it.toString(Charsets.UTF_8).startsWith("NERR") }
                assertEquals(3, output.size)
                assertEquals("NZTD", output[1].copyOfRange(0, 4).toString(Charsets.UTF_8))
                assertTrue(output[2].toString(Charsets.UTF_8).startsWith("NERR"))
                assertTrue(output.none { it.toString(Charsets.UTF_8).contains("diagnostic") })
                assertTrue(closed.get())
            }
        } finally { assertTrue(target.delete()) }
    }

    @Test fun framedDownloadsDistinguishEmptyRegularFilesAndFifos() = runBlocking {
        val directory = File(deviceApplication.cacheDir, "framed-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val empty = File(directory, "empty").apply { check(createNewFile()) }
            val body = byteArrayOf(0, 1, -1, 10)
            val file = File(directory, "普通 文件").apply { writeBytes(body) }
            val symlink = File(directory, "link").apply { Os.symlink(file.path, path) }
            val fifo = File(directory, "pipe").apply { Os.mkfifo(path, 384) }
            for (shellMode in listOf(false, true)) {
                val replaced = File(directory, "replaced").apply { createNewFile() }
                val adapter = object : DownloadShell(shellMode) {
                    override fun openFile(path: String): InputStream {
                        if (path == replaced.path) {
                            check(replaced.delete())
                            Os.mkfifo(path, 384)
                        }
                        if (path == symlink.path) {
                            // The new inode has a different length from the old symlink target.
                            val replacement = File(directory, "replacement").apply { writeBytes(body) }
                            Os.rename(replacement.path, file.path)
                        }
                        val process = ProcessBuilder("sh").start()
                        return openCommandInput(process, downloadFileCommand(deviceApplication.applicationInfo.sourceDir, path)) {
                            process.destroy()
                            listOf(process.outputStream, process.inputStream, process.errorStream).forEach { runCatching { it.close() } }
                        }
                    }
                }
                // A successful transfer after the FIFO also checks that its error leaves v2 usable.
                val specialFile = if (shellMode) replaced else fifo
                if (shellMode) file.writeText("old inode")
                val frames = exchange(adapter, listOf(byteArrayOf(3, 2), download(empty), download(specialFile), download(symlink))) {
                    it.contentEquals(sizeFrame("NZDE", body.size.toLong()))
                }.drop(1)
                assertArrayEquals("NZHI".toByteArray() + 2.toByte(), frames[0])
                assertArrayEquals(sizeFrame("NZTD", 0), frames[1])
                assertArrayEquals(sizeFrame("NZDE", 0), frames[2])
                val fifoFrames = frames.subList(3, frames.size - 3)
                assertTrue("shell=$shellMode", fifoFrames.single().toString(Charsets.UTF_8).startsWith("NERR"))
                assertArrayEquals(sizeFrame("NZTD", body.size.toLong()), frames[frames.size - 3])
                assertArrayEquals("NZDC".toByteArray() + body, frames[frames.size - 2])
            }
        } finally { assertTrue(directory.deleteRecursively()) }
    }

    @Test fun shellOnlyFileDownloadsWithTheHelpersLengthAndExitStatus() = runBlocking {
        val directory = "/data/local/tmp/nezha-download-" + UUID.randomUUID()
        val target = File(directory, "payload")
        val body = "shell-only".toByteArray()
        // Old userdebug images may run UiAutomation under root. Drop to the same UID used by adb shell.
        val dropRoot = shellStream("id -u").bufferedReader().use { it.readText().trim() } == "0"
        fun shellText(script: String) = shellStream(script, dropRoot).bufferedReader().use { it.readText().trim() }
        assertEquals("2000", shellText("id -u"))
        assertEquals("ok", shellText("umask 077 && mkdir $directory && echo ok"))
        try {
            assertEquals("ok", shellText("umask 077 && printf shell-only > $target && echo ok"))
            assertFalse(target.canRead())
            try {
                target.inputStream().use { fail("Application UID opened the shell-only file") }
            } catch (_: FileNotFoundException) { }

            for (framed in listOf(false, true)) {
                val status = "$directory/exit-$framed"
                var verified = false
                val adapter = object : DownloadShell(true) {
                    override fun openFile(path: String): InputStream {
                        val helper = downloadFileCommand(deviceApplication.applicationInfo.sourceDir, path)
                        return shellStream("$helper; echo \$? > $status", dropRoot)
                    }
                    override suspend fun verifyOutput(input: InputStream) {
                        assertEquals("helper exit status", "0", shellText("cat $status"))
                        verified = true
                    }
                }
                val requests = if (framed) listOf(byteArrayOf(3, 2), download(target)) else listOf(download(target))
                val end = sizeFrame("NZDE", body.size.toLong())
                val frames = exchange(adapter, requests) {
                    it.contentEquals(if (framed) end else body) || it.toString(Charsets.UTF_8).startsWith("NERR")
                }.drop(if (framed) 2 else 1)
                assertEquals(if (framed) 3 else 2, frames.size)
                assertArrayEquals(sizeFrame("NZTD", body.size.toLong()), frames[0])
                assertArrayEquals(if (framed) "NZDC".toByteArray() + body else body, frames[1])
                if (framed) assertArrayEquals(end, frames[2])
                assertTrue("reader exit was checked", verified)
            }
        } finally {
            assertEquals("ok", shellText("rm -f $target $directory/exit-false $directory/exit-true && rmdir $directory && echo ok"))
        }
    }

    private fun shellStream(script: String, dropRoot: Boolean = false): InputStream {
        // API 23 UiAutomation uses Runtime.exec(String). Rejoin its whitespace-separated arguments
        // inside sh so the helper's shell quoting, redirections and exit status are preserved.
        val shell = if (dropRoot) "su 2000 sh" else "sh"
        val command = "$shell -c eval\${IFS}\"\$*\" -- $script"
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output)
    }

    private fun download(file: File) = byteArrayOf(1) + file.path.toByteArray()
    private fun sizeFrame(tag: String, size: Long) = tag.toByteArray() + ByteBuffer.allocate(8).putLong(size).array()

    private abstract class DownloadShell(private val authorized: Boolean) : PrivilegedFileShell {
        override fun isAuthorized() = authorized
        override fun atomicCommitCommand(): String = error("Unexpected commit")
        override fun canonicalTargetCommand(): String = error("Unexpected canonicalization")
        override fun directoryListCommand(path: String): String = error("Unexpected listing")
        override suspend fun run(command: String, timeoutMillis: Long, input: File?): ShellCommandResult =
            error("Unexpected query")
        override suspend fun verifyOutput(input: InputStream) {
            if (input is CommandInputStream) input.verifyExit()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun exchange(
        adapter: PrivilegedFileShell,
        requests: List<ByteArray>,
        isLast: (ByteArray) -> Boolean
    ): List<ByteArray> {
        val output = mutableListOf<ByteArray>()
        val manager = FileManager(ContextWrapper(deviceApplication), "device-integrity", { outgoing -> channelFlow {
            val complete = CompletableDeferred<Unit>()
            val collector = launch { outgoing.collect {
                val bytes = it.data.toByteArray()
                output += bytes
                if (isLast(bytes)) complete.complete(Unit)
            } }
            try {
                for (request in requests) {
                    send(IOStreamData.newBuilder().setData(ByteString.copyFrom(request)).build())
                }
                withTimeout(15_000) { complete.await() }
            } finally { collector.cancel() }
        } }, shell = adapter, downloads = ShellDownloadSource(adapter))
        withTimeout(20_000) { manager.run() }
        return output
    }
}
