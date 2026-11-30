package com.nezhahq.agent.util

import java.io.InputStream
import java.io.OutputStream

internal class CapturedProcess private constructor(
    private val delegate: Process,
    private val stdin: OutputStream,
    private val stdout: InputStream,
    private val stderr: InputStream
) : Process() {
    private val streamLock = Any()
    private var stdinClosed = false
    private var stdoutClosed = false
    private var stderrClosed = false

    override fun getOutputStream() = stdin
    override fun getInputStream() = stdout
    override fun getErrorStream() = stderr
    override fun waitFor() = delegate.waitFor()
    override fun exitValue() = delegate.exitValue()
    override fun destroy() = delegate.destroy()

    fun closeStreams() = synchronized(streamLock) {
        val failures = mutableListOf<Throwable>()
        fun attempt(close: () -> Unit, complete: () -> Unit) {
            try { close(); complete() } catch (failure: Exception) { failures += failure }
        }
        if (!stdinClosed) attempt(stdin::close) { stdinClosed = true }
        if (!stdoutClosed) attempt(stdout::close) { stdoutClosed = true }
        if (!stderrClosed) attempt(stderr::close) { stderrClosed = true }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).filter { it !== first }.forEach(first::addSuppressed)
            throw first
        }
    }

    companion object {
        fun capture(process: Process): CapturedProcess {
            if (process is CapturedProcess) return process
            var input: OutputStream? = null
            var output: InputStream? = null
            var error: InputStream? = null
            try {
                input = process.outputStream
                output = process.inputStream
                error = process.errorStream
                return CapturedProcess(process, input, output, error)
            } catch (failure: Throwable) {
                runCatching { process.destroy() }
                listOfNotNull(input, output, error).forEach { stream -> runCatching { stream.close() } }
                throw failure
            }
        }
    }
}
