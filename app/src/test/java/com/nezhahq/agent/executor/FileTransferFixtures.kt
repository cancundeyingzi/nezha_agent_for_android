package com.nezhahq.agent.executor

import com.nezhahq.agent.util.ShellCommandResult
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal object NoPrivilegedFileShell : PrivilegedFileShell {
    override fun isAuthorized() = false
    override fun atomicCommitCommand(): String = error("Unexpected privileged commit")
    override fun canonicalTargetCommand(): String = error("Unexpected privileged canonicalization")
    override fun directoryListCommand(path: String): String = error("Unexpected privileged listing")
    override suspend fun run(command: String, timeoutMillis: Long, input: File?): ShellCommandResult =
        error("Unexpected privileged command")
    override fun openOutput(command: String): InputStream? = error("Unexpected privileged stream")
}

internal fun hostUploadWriter(shell: PrivilegedFileShell = NoPrivilegedFileShell) = UploadTargetWriter(shell) { source, target ->
    replaceFile(source, target, rename = { staging, destination ->
        Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    }, resolveTarget = File::getCanonicalFile, preserveAttributes = { _, _ -> })
}
