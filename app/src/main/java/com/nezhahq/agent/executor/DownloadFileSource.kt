package com.nezhahq.agent.executor

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.nezhahq.agent.mcp.fs.FsPlatformRules
import com.nezhahq.agent.util.Logger
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/** Where a download's bytes come from. A null result means the file cannot be served. */
internal interface DownloadFileSource {
    suspend fun open(path: String): OpenedDownload?

    suspend fun verifyComplete(input: InputStream) = Unit
}

/** Read the length once, after the caller can close [input] on cancellation. */
internal class OpenedDownload(val input: InputStream, val readLength: () -> Long)

/**
 * Reads through the elevated shell when it is authorized, and directly otherwise.
 *
 * The shell comes first for the same reason directory listing prefers it: scoped storage can refuse
 * a direct read of a file the user expects to reach once they have granted elevation.
 */
internal class ShellDownloadSource(private val shell: PrivilegedFileShell) : DownloadFileSource {
    override suspend fun verifyComplete(input: InputStream) = shell.verifyOutput(input)

    override suspend fun open(path: String): OpenedDownload? {
        if (shell.isAuthorized()) {
            val privileged = shell.openFile(path)
            if (privileged != null) return OpenedDownload(privileged) { DataInputStream(privileged).readLong() }
            Logger.i("FileManager: 高权限读取不可用，回退到直接读取")
        }
        return try {
            openRegularDownload(path)
        } catch (_: Exception) {
            null
        }
    }
}

/** Follow symlinks, but never wait for a FIFO writer. Inspect the descriptor that supplies the bytes. */
internal fun openRegularDownload(path: String): OpenedDownload {
    val closeOnExec = FsPlatformRules.closeOnExecFlagForNoFollow(OsConstants.O_NOFOLLOW)
        ?: throw IOException("无法确定文件打开标志")
    val fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or closeOnExec, 0)
    try {
        val stat = Os.fstat(fd)
        if (!OsConstants.S_ISREG(stat.st_mode)) throw IOException("不是普通文件")
        val input = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd))
        return OpenedDownload(input) { stat.st_size }
    } finally {
        Os.close(fd)
    }
}
