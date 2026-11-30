package com.nezhahq.agent.executor

import android.content.Context
import com.nezhahq.agent.util.RootShell
import com.nezhahq.agent.util.CommandInputStream
import com.nezhahq.agent.util.ShellCommandResult
import java.io.File
import java.io.InputStream

/**
 * What the file manager asks of an elevated shell.
 *
 * Authorization is decided by the implementation on every call, so a grant revoked mid-session
 * stops the next operation rather than the next session. [isAuthorized] only lets a caller choose
 * its strategy and wording up front; it is never the check that protects anything.
 */
internal interface PrivilegedFileShell {
    fun isAuthorized(): Boolean
    fun atomicCommitCommand(): String
    fun canonicalTargetCommand(): String
    fun directoryListCommand(path: String): String

    /** Runs [command] to completion on its own process. [input] is streamed to its standard input. */
    suspend fun run(command: String, timeoutMillis: Long, input: File? = null): ShellCommandResult

    /** Streams an eight-byte big-endian length followed by file bytes, or null if elevation is unavailable. */
    fun openFile(path: String): InputStream?

    suspend fun verifyOutput(input: InputStream) = Unit
}

/** The process-wide Root/Shizuku boundary, which re-checks authorization for each operation. */
internal class RootFileShell(private val context: Context) : PrivilegedFileShell {
    override fun isAuthorized(): Boolean = RootShell.isAuthorized()
    override fun atomicCommitCommand(): String = atomicFileCommitCommand(context.applicationInfo.sourceDir)
    override fun canonicalTargetCommand(): String = canonicalFileTargetCommand(context.applicationInfo.sourceDir)
    override fun directoryListCommand(path: String): String =
        directoryListCommand(context.applicationInfo.sourceDir, path)

    override suspend fun run(command: String, timeoutMillis: Long, input: File?): ShellCommandResult =
        RootShell.executeIsolatedResult(command, timeoutMillis, input)

    override fun openFile(path: String): InputStream? =
        RootShell.openCommandInputStream(downloadFileCommand(context.applicationInfo.sourceDir, path))

    override suspend fun verifyOutput(input: InputStream) {
        if (input is CommandInputStream) input.verifyExit()
    }
}
