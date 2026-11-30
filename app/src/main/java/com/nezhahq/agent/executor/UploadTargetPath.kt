package com.nezhahq.agent.executor

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

/** Java resolves private-path aliases; newer libcore may leave a dangling final symlink intact. */
internal fun resolveUploadTarget(
    requested: File,
    canonicalize: (File) -> File = File::getCanonicalFile,
    requireParent: (File) -> Unit = ::requireUploadTargetParent,
    finalLink: (File) -> String? = ::readUploadTargetLink
): File {
    var candidate = requested
    val visited = HashSet<String>()
    var followed = 0
    while (true) {
        // Preserve the raw "..": missing/../target is not a usable path merely because Java
        // can lexically fold it to target. Repeat this check after every followed final link.
        val raw = candidate.absoluteFile
        requireParent(raw.parentFile ?: throw IOException("Upload target has no parent"))
        // Older libcore can expand a leaf link AND hide its invalid missing/.. parent in one
        // canonical call. Read that link first so its original destination gets the next check.
        val rawDestination = finalLink(raw)
        val inspected = if (rawDestination != null) raw else canonicalize(raw)
        val destination = rawDestination ?: finalLink(inspected) ?: return inspected
        if (!visited.add(inspected.path)) throw IOException("Upload target contains a symlink cycle")
        if (destination.isEmpty() || followed++ >= 40) throw IOException("Upload target has too many symlinks")
        val link = File(destination)
        candidate = if (link.isAbsolute) link else File(inspected.parentFile, destination)
    }
}

private fun readUploadTargetLink(target: File): String? {
    val stat = try {
        Os.lstat(target.path)
    } catch (failure: ErrnoException) {
        if (failure.errno != OsConstants.ENOENT) throw failure
        // ENOENT is accepted only for the final name, never an absent/inaccessible ancestor.
        val parent = target.parentFile ?: throw IOException("Upload target has no parent")
        requireUploadTargetParent(parent)
        return null
    }
    return if (OsConstants.S_ISLNK(stat.st_mode)) Os.readlink(target.path) else null
}

private fun requireUploadTargetParent(parent: File) {
    check(OsConstants.S_ISDIR(Os.stat(parent.path).st_mode)) { "Upload target parent is not a directory" }
}
