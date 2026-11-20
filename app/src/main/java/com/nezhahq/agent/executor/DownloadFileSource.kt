package com.nezhahq.agent.executor

import com.nezhahq.agent.util.Logger
import com.nezhahq.agent.util.shellEscape
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** Where a download's bytes come from. A null result means the file cannot be served. */
internal interface DownloadFileSource {
    suspend fun size(path: String): Long?
    suspend fun open(path: String): InputStream?

    suspend fun verifyComplete(input: InputStream) = Unit
}

/**
 * Reads through the elevated shell when it is authorized, and directly otherwise.
 *
 * The shell comes first for the same reason directory listing prefers it: scoped storage can refuse
 * a direct read of a file the user expects to reach once they have granted elevation.
 */
internal class ShellDownloadSource(private val shell: PrivilegedFileShell) : DownloadFileSource {
    override suspend fun size(path: String): Long? = shell.sizeOf(path)

    override suspend fun verifyComplete(input: InputStream) = shell.verifyOutput(input)

    override suspend fun open(path: String): InputStream? {
        if (shell.isAuthorized()) {
            val privileged = shell.openOutput("cat ${shellEscape(path)}")
            if (privileged != null) return privileged
            Logger.i("FileManager: 高权限读取不可用，回退到直接读取")
        }
        return try {
            File(path).takeIf { it.exists() && it.canRead() }?.let(::FileInputStream)
        } catch (_: Exception) {
            null
        }
    }
}
