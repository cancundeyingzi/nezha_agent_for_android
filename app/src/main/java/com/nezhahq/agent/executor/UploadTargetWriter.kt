package com.nezhahq.agent.executor

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.os.Build
import androidx.annotation.RequiresApi
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFileCoordinator
import com.nezhahq.agent.util.executeIsolatedShellCommand
import com.nezhahq.agent.util.ShellSession
import com.nezhahq.agent.util.shellEscape
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class UploadTargetWriter(
    private val shell: PrivilegedFileShell,
    private val replaceOrdinary: suspend (File, File) -> Unit = { source, target -> replaceFile(source, target) }
) {
    suspend fun save(source: File, targetPath: String): String? = withContext(Dispatchers.IO) {
        if (targetPath.isBlank() || '\u0000' in targetPath) return@withContext "目标路径无效"
        val target = File(targetPath)
        if (target.isDirectory) return@withContext "目标是目录"
        try {
            replaceOrdinary(source, target)
            return@withContext null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: WorkspaceFailure) {
            if (failure.message !in setOf("permission_denied", "not_found", "io_error") || !shell.isAuthorized()) {
                return@withContext failure.message
            }
        } catch (_: Exception) {
            if (!shell.isAuthorized()) return@withContext "普通写入失败且未授权高权限写入"
        }
        val result = try {
            WorkspaceFileCoordinator.reservePrivilegedLegacy().use {
                shell.run(privilegedSaveScript(targetPath, source.length(), shell.atomicCommitCommand(),
                    shell.canonicalTargetCommand()), 120_000L, input = source)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: WorkspaceFailure) {
            return@withContext failure.message
        } catch (_: Exception) {
            return@withContext "高权限保存失败"
        }
        when {
            result.successful -> null
            result.timedOut -> "高权限保存超时"
            result.exitCode == 71 -> "创建目标目录失败"
            result.exitCode == 72 -> "写入临时文件失败"
            result.exitCode == 73 -> "保留目标文件属性失败"
            result.exitCode == 74 -> "目标类型或路径无效"
            result.exitCode == 75 -> "临时文件长度校验失败"
            result.exitCode == 76 -> "原子替换目标文件失败"
            else -> "高权限执行结果不完整"
        }
    }
}

internal fun privilegedSaveScript(targetPath: String, expectedBytes: Long, commitCommand: String, canonicalCommand: String): String {
    require(expectedBytes >= 0)
    val stagingName = ".nezha-upload-${UUID.randomUUID()}.tmp"
    return """
        {
        umask 077
        target=${shellEscape(targetPath)}
        [ -d "${'$'}target" ] && exit 74
        mkdir -p "${'$'}(dirname "${'$'}target")" || exit 71
        target=${'$'}($canonicalCommand && printf '.') || exit 74
        target=${'$'}{target%.}
        [ -n "${'$'}target" ] || exit 74
        case "${'$'}target" in */.[nN][eE][zZ][hH][aA]-[mM][cC][pP]-[sS][tT][aA][gG][eE]-*) exit 74 ;; esac
        if [ -e "${'$'}target" ] && [ ! -f "${'$'}target" ]; then exit 74; fi
        stage="${'$'}(dirname "${'$'}target")/$stagingName"
        (set -C; : > "${'$'}stage") || exit 72
        trap 'rm -f "${'$'}stage"' 0
        trap 'exit 77' HUP INT TERM
        cat > "${'$'}stage" || exit 72
        [ "${'$'}(stat -c %s "${'$'}stage")" = '$expectedBytes' ] || exit 75
        if [ -e "${'$'}target" ] && [ ! -f "${'$'}target" ]; then exit 74; fi
        if [ -e "${'$'}target" ]; then
            attributes=${'$'}(stat -c '%a %u %g' "${'$'}target") || exit 73
            set -f
            set -- ${'$'}attributes
            [ "${'$'}#" = 3 ] || exit 73
            if [ "${'$'}(stat -c '%u:%g' "${'$'}stage")" != "${'$'}2:${'$'}3" ]; then
                chown "${'$'}2:${'$'}3" "${'$'}stage" || exit 73
            fi
            case "${'$'}1" in
                [0-7][0-7][0-7][0-7]) mode=${'$'}{1#?} ;;
                [0-7]|[0-7][0-7]|[0-7][0-7][0-7]) mode=${'$'}1 ;;
                *) exit 73 ;;
            esac
            chmod "${'$'}mode" "${'$'}stage" || exit 73
            context=${'$'}(/system/bin/toybox ls -Zd "${'$'}target") || exit 73
            context=${'$'}{context%% *}
            staged_context=${'$'}(/system/bin/toybox ls -Zd "${'$'}stage") || exit 73
            staged_context=${'$'}{staged_context%% *}
            if [ "${'$'}context" != "${'$'}staged_context" ]; then
                chcon "${'$'}context" "${'$'}stage" || exit 73
            fi
        fi
        $commitCommand || exit 76
        exit 0
        }
    """.trimIndent()
}

internal suspend fun replaceFile(
    source: File,
    requestedTarget: File,
    rename: (File, File) -> Boolean = File::renameTo,
    resolveTarget: (File) -> File = { resolveUploadTarget(it) },
    preserveAttributes: suspend (File, File) -> Unit = { target, staged -> preserveUploadAttributes(target, staged) },
    copy: suspend (File, File) -> Unit = { input, output ->
        input.inputStream().use { reader ->
            FileOutputStream(output).use { writer ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = reader.read(buffer)
                    if (count < 0) break
                    writer.write(buffer, 0, count)
                }
                writer.fd.sync()
            }
        }
    }
) {
    // Preserve fresh nested targets before the resolver distinguishes a missing leaf from a
    // missing symlink destination directory. Only prepare the requested parent, not every alias.
    requestedTarget.absoluteFile.parentFile?.canonicalFile?.mkdirs()
    val target = resolveTarget(requestedTarget)
    val directory = target.parentFile ?: throw IOException("Upload target has no directory")
    directory.mkdirs()
    if (target.isDirectory) throw IOException("Upload target is a directory")
    WorkspaceFileCoordinator.reserveLegacy(target).use {
        WorkspaceFileCoordinator.reserveLegacySpace(directory, source.length()).use {
            val staging = File.createTempFile(".nezha-upload-", ".tmp", directory)
            try {
                copy(source, staging)
                if (staging.length() != source.length()) throw IOException("Staged upload is incomplete")
                preserveAttributes(target, staging)
                currentCoroutineContext().ensureActive()
                if (!rename(staging, target)) throw IOException("Staged upload could not replace its target")
            } finally {
                staging.delete()
            }
        }
    }
}

private suspend fun preserveUploadAttributes(target: File, staging: File) {
    if (!target.exists()) {
        Os.chmod(staging.path, 384)
        return
    }
    val original = Os.stat(target.path)
    require(OsConstants.S_ISREG(original.st_mode)) { "Upload target is not a regular file" }
    val staged = Os.stat(staging.path)
    if (original.st_uid != staged.st_uid || original.st_gid != staged.st_gid) {
        Os.chown(staging.path, original.st_uid, original.st_gid)
    }
    Os.chmod(staging.path, original.st_mode and 0x1ff) // Inherit rwx bits only (0777).
    if (Build.VERSION.SDK_INT >= 26) {
        Api26UploadFileContexts.preserve(target, staging)
    } else {
        val process = ProcessBuilder("/system/bin/sh").redirectErrorStream(true).start()
        val script = """
            original=${'$'}(/system/bin/toybox ls -Zd ${shellEscape(target.path)}) || exit 1
            staged=${'$'}(/system/bin/toybox ls -Zd ${shellEscape(staging.path)}) || exit 1
            [ "${'$'}{original%% *}" = "${'$'}{staged%% *}" ]
        """.trimIndent()
        val result = executeIsolatedShellCommand(process, script, 5_000, { ShellSession.destroyProcess(process) })
        if (!result.successful) throw IOException("Upload file context could not be preserved")
    }
}

@RequiresApi(26)
private object Api26UploadFileContexts {
    fun preserve(target: File, staging: File) {
        val context = fileContext(target)
        if (context != null && !context.contentEquals(fileContext(staging))) {
            Os.setxattr(staging.path, "security.selinux", context, 0)
        }
    }

    private fun fileContext(file: File): ByteArray? = try {
        Os.getxattr(file.path, "security.selinux")
    } catch (failure: ErrnoException) {
        if (failure.errno != OsConstants.ENODATA && failure.errno != OsConstants.EOPNOTSUPP) throw failure
        null
    }
}
