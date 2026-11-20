package com.nezhahq.agent.util

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal class CommandInputStream(
    private val process: Process,
    private val closeProcess: () -> Unit
) : InputStream() {
    private val delegate = process.inputStream
    override fun read() = delegate.read()
    override fun read(buffer: ByteArray) = delegate.read(buffer)
    override fun read(buffer: ByteArray, offset: Int, length: Int) = delegate.read(buffer, offset, length)
    override fun available() = delegate.available()
    override fun close() = closeProcess()

    suspend fun verifyExit() {
        val exit = withTimeoutOrNull(DEFAULT_SHELL_TIMEOUT_MS) {
            var result: Int? = null
            while (result == null) {
                result = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
                if (result == null) delay(10)
            }
            result
        }
        if (exit != 0) throw IOException("File reader did not exit successfully")
    }
}

internal fun openCommandInput(process: Process, command: String, close: () -> Unit): CommandInputStream {
    try {
        process.outputStream.apply {
            write("exec $command 2>/dev/null\n".toByteArray(Charsets.UTF_8))
            flush()
        }
        return CommandInputStream(process, close)
    } catch (failure: Throwable) {
        close()
        throw failure
    }
}
