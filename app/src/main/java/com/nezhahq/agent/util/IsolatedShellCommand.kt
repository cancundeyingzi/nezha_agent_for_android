package com.nezhahq.agent.util

import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ShellCommandResult(
    val output: String = "",
    val exitCode: Int? = null,
    val timedOut: Boolean = false,
    val outputComplete: Boolean = false,
    val truncated: Boolean = false,
    /** False when the command stopped reading before its whole input payload had been written. */
    val inputDelivered: Boolean = true
) {
    val successful: Boolean
        get() = exitCode == 0 && !timedOut && outputComplete && !truncated && inputDelivered
}

/**
 * The caller owns authorization/registration; this function always returns that ownership via close.
 *
 * With [input], the file's bytes follow [command] on the shell's standard input and end it. The
 * shell hands those bytes to whatever [command] runs, so [command] has to be one compound command:
 * a shell parses a compound command completely before executing any of it, whereas the lines after
 * a simple command would be read from the same stream as the payload. Sending the content this way
 * means the shell never has to open a file it may not be allowed to read — an ADB-identity shell
 * cannot read the application's private directories.
 */
internal suspend fun executeIsolatedShellCommand(
    process: Process,
    command: String,
    timeoutMillis: Long,
    close: () -> Unit,
    maxOutputBytes: Int = MAX_SHELL_OUTPUT_BYTES,
    input: File? = null
): ShellCommandResult = withContext(Dispatchers.IO) {
    var output = ProcessOutput("", truncated = false, complete = false)
    var inputDelivered = true
    try {
        withTimeoutOrNull(timeoutMillis) {
            suspendCancellableCoroutine { continuation ->
                // Destroying the process, rather than interrupting an IO thread, unblocks its pipes.
                continuation.invokeOnCancellation { close() }
                if (!continuation.isActive) return@suspendCancellableCoroutine
                try {
                    inputDelivered = writeCommand(process.outputStream, command, input)
                    output = readProcessOutput(process.inputStream, maxOutputBytes)
                    // Untimed waitFor is available on API 23; the same deadline/cancellation closes
                    // the process even when stdout has closed before the process itself exits.
                    val exit = process.waitFor()
                    continuation.resume(ShellCommandResult(output.output, exit,
                        outputComplete = output.complete, truncated = output.truncated,
                        inputDelivered = inputDelivered))
                } catch (failure: Exception) {
                    continuation.resumeWithException(failure)
                }
            }
        } ?: ShellCommandResult(output.output, timedOut = true,
            outputComplete = output.complete, truncated = output.truncated, inputDelivered = inputDelivered)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Logger.e("RootShell: 隔离命令执行失败", failure)
        ShellCommandResult(output.output, outputComplete = output.complete, truncated = output.truncated,
            inputDelivered = inputDelivered)
    } finally {
        close()
    }
}

/**
 * Returns whether the whole payload reached the shell.
 *
 * A command that fails before consuming its input exits and closes the pipe, which surfaces here as
 * a write failure. That is an outcome to report, not an error to throw: the exit status and output
 * still have to be collected, and they say why the command gave up.
 */
private fun writeCommand(stdin: OutputStream, command: String, input: File?): Boolean {
    if (input == null) {
        stdin.write("$command\nexit\n".toByteArray(Charsets.UTF_8))
        stdin.flush()
        return true
    }
    stdin.write("$command\n".toByteArray(Charsets.UTF_8))
    return try {
        input.inputStream().use { it.copyTo(stdin, INPUT_COPY_BUFFER_BYTES) }
        true
    } catch (_: IOException) {
        false
    } finally {
        // End of input is what lets the consuming command finish, delivered or not.
        try {
            stdin.close()
        } catch (_: IOException) {
        }
    }
}

private const val INPUT_COPY_BUFFER_BYTES = 64 * 1024
