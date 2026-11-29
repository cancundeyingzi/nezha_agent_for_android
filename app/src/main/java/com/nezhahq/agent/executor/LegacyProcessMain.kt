package com.nezhahq.agent.executor

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.nezhahq.agent.mcp.helper.HelperSessionIdentity
import com.nezhahq.agent.util.shellEscape
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

object LegacyProcessMain {
    @JvmStatic
    fun main(arguments: Array<String>) {
        try {
            when {
                arguments.size == 3 && arguments[0] == "command" ->
                    runLegacyCommandChild(arguments[1], arguments[2])
                arguments.size == 3 && arguments[0] == "rename" -> Os.rename(arguments[1], arguments[2])
                arguments.size == 2 && arguments[0] == "canonical" -> print(resolveUploadTarget(File(arguments[1])).path)
                arguments.size == 2 && arguments[0] == "list" -> listDirectory(File(arguments[1]))
                arguments.size == 2 && arguments[0] == "read" -> {
                    val file = openRegularDownload(arguments[1])
                    file.input.use { input ->
                        DataOutputStream(FileOutputStream(FileDescriptor.out)).use { output ->
                            output.writeLong(file.readLength())
                            input.copyTo(output, 64 * 1024)
                        }
                    }
                }
                arguments.size == 5 && arguments[0] == "signal" -> signalSession(arguments)
                arguments.size == 1 && arguments[0] == "terminal" -> {
                    val pid = Os.getpid()
                    try {
                        check(Os.setsid() == pid)
                    } catch (failure: ErrnoException) {
                        if (failure.errno != OsConstants.EPERM || !ownsSession(pid)) throw failure
                    }
                    check(ownsSession(pid))
                    Os.unsetenv("CLASSPATH")
                    Os.execv("/system/bin/sh", arrayOf("sh"))
                    error("Terminal exec returned")
                }
                else -> exitProcess(2)
            }
        } catch (_: Throwable) {
            exitProcess(1)
        }
        exitProcess(0)
    }

    private fun ownsSession(pid: Int): Boolean = FileInputStream("/proc/self/stat").use {
        HelperSessionIdentity.readOwnedSession(it, pid)
    }

    private fun listDirectory(directory: File) {
        val entries = directory.listFiles() ?: throw IOException("Cannot list directory")
        System.out.bufferedWriter(Charsets.UTF_8).use { output ->
            for (entry in entries.sortedBy { it.name }) {
                val isDirectory = try {
                    OsConstants.S_ISDIR(Os.lstat(entry.path).st_mode)
                } catch (_: ErrnoException) {
                    false
                }
                output.write(if (isDirectory) "1" else "0")
                output.write(entry.name)
                output.write(0)
            }
        }
        check(!System.out.checkError())
    }

    private fun signalSession(arguments: Array<String>) {
        val uid = arguments[1].toInt()
        val pid = arguments[2].toInt()
        val started = arguments[3].toLong()
        require(uid >= 0 && pid > 1 && started > 0)
        check(Os.getuid() == uid && Os.geteuid() == uid)
        val signal = when (arguments[4]) {
            "INT" -> OsConstants.SIGINT
            "KILL" -> OsConstants.SIGKILL
            else -> error("Unsupported terminal signal")
        }
        val current = try {
            FileInputStream(Os.open("/proc/$pid/stat", OsConstants.O_RDONLY, 0)).use {
                HelperSessionIdentity.readSnapshot(it, pid) ?: error("Unreadable terminal identity")
            }
        } catch (failure: ErrnoException) {
            if (failure.errno != OsConstants.ENOENT && failure.errno != OsConstants.ESRCH) throw failure
            null
        }
        if (current != null) {
            check(current.ownsSession && current.startTimeTicks == started)
            check(Os.stat("/proc/$pid").st_uid == uid)
        }
        if (!processGroupExists(pid)) return
        check(current != null) { "Terminal group leader identity is unavailable" }
        try {
            Os.kill(-pid, signal)
        } catch (failure: ErrnoException) {
            if (failure.errno != OsConstants.ESRCH) throw failure
        }
        if (signal == OsConstants.SIGKILL) {
            val deadline = System.nanoTime() + 1_000_000_000L
            while (processGroupExists(pid)) {
                if (System.nanoTime() >= deadline) throw IOException("Terminal group exit is unconfirmed")
                Thread.sleep(10)
            }
        }
    }

}

internal fun processGroupExists(pid: Int): Boolean = try {
    Os.kill(-pid, 0)
    true
} catch (failure: ErrnoException) {
    if (failure.errno != OsConstants.ESRCH) throw failure
    false
}

internal fun atomicFileCommitCommand(apk: String): String =
    "CLASSPATH=${shellEscape(apk)} /system/bin/app_process /system/bin " +
        "com.nezhahq.agent.executor.LegacyProcessMain rename \"\$stage\" \"\$target\""

internal fun canonicalFileTargetCommand(apk: String): String =
    "CLASSPATH=${shellEscape(apk)} /system/bin/app_process /system/bin " +
        "com.nezhahq.agent.executor.LegacyProcessMain canonical \"\$target\""

internal fun directoryListCommand(apk: String, path: String): String =
    "CLASSPATH=${shellEscape(apk)} /system/bin/app_process /system/bin " +
        "com.nezhahq.agent.executor.LegacyProcessMain list ${shellEscape(path)}"

internal fun downloadFileCommand(apk: String, path: String): String =
    "/system/bin/env CLASSPATH=${shellEscape(apk)} /system/bin/app_process /system/bin " +
        "com.nezhahq.agent.executor.LegacyProcessMain read ${shellEscape(path)}"

internal fun terminalLaunchCommand(apk: String): String =
    "CLASSPATH=${shellEscape(apk)} exec /system/bin/app_process /system/bin " +
        "com.nezhahq.agent.executor.LegacyProcessMain terminal"
