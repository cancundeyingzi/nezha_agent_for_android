package com.nezhahq.agent.device

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.protobuf.ByteString
import com.nezhahq.agent.executor.FileManager
import com.nezhahq.agent.executor.PrivilegedFileShell
import com.nezhahq.agent.executor.ShellDownloadSource
import com.nezhahq.agent.util.CommandInputStream
import com.nezhahq.agent.util.ShellCommandResult
import com.nezhahq.agent.util.openCommandInput
import java.io.File
import java.io.InputStream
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
            for (readerCommand in listOf("printf diagnostic >&2; exit 1", "printf abc; exit 1")) {
                val process = ProcessBuilder("sh").redirectErrorStream(true).start()
                val closed = AtomicBoolean()
                val adapter = object : PrivilegedFileShell {
                    override fun isAuthorized() = true
                    override fun atomicCommitCommand(): String = error("Unexpected commit")
                    override fun canonicalTargetCommand(): String = error("Unexpected canonicalization")
                    override fun directoryListCommand(path: String): String = error("Unexpected listing")
                    override suspend fun run(command: String, timeoutMillis: Long, input: File?): ShellCommandResult =
                        error("Unexpected query")
                    override fun openOutput(command: String): InputStream =
                        openCommandInput(process, "sh -c '$readerCommand'") {
                            if (closed.compareAndSet(false, true)) {
                                process.destroy()
                                listOf(process.outputStream, process.inputStream, process.errorStream)
                                    .forEach { runCatching { it.close() } }
                            }
                        }
                    override suspend fun verifyOutput(input: InputStream) = (input as CommandInputStream).verifyExit()
                }
                val output = exchange(target, adapter)
                assertEquals(3, output.size)
                assertEquals("NZTD", output[1].copyOfRange(0, 4).toString(Charsets.UTF_8))
                assertTrue(output[2].toString(Charsets.UTF_8).startsWith("NERR"))
                assertTrue(output.none { it.toString(Charsets.UTF_8).contains("diagnostic") })
                assertTrue(closed.get())
            }
        } finally { assertTrue(target.delete()) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun exchange(target: File, adapter: PrivilegedFileShell): List<ByteArray> {
        val output = mutableListOf<ByteArray>()
        val manager = FileManager(ContextWrapper(deviceApplication), "device-integrity", { outgoing -> channelFlow {
            val complete = CompletableDeferred<Unit>()
            val collector = launch { outgoing.collect {
                output += it.data.toByteArray()
                if (it.data.toStringUtf8().startsWith("NERR")) complete.complete(Unit)
            } }
            try {
                repeat(2) {
                    send(IOStreamData.newBuilder().setData(ByteString.copyFrom(byteArrayOf(1) + target.path.toByteArray())).build())
                }
                withTimeout(5_000) { complete.await() }
            } finally { collector.cancel() }
        } }, shell = adapter, downloads = ShellDownloadSource(adapter))
        withTimeout(10_000) { manager.run() }
        return output
    }
}
