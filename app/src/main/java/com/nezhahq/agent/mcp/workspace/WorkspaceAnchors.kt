package com.nezhahq.agent.mcp.workspace

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.annotation.RequiresApi
import com.nezhahq.agent.mcp.fs.FsPlatformRules
import com.nezhahq.agent.mcp.fs.pinDirectoryDescriptor
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException

internal inline fun <T> fileCall(block: () -> T): T = try {
    block()
} catch (failure: ErrnoException) {
    throw WorkspaceFailure(when (failure.errno) {
        OsConstants.ENOENT -> "not_found"
        OsConstants.EACCES, OsConstants.EPERM, OsConstants.ELOOP, OsConstants.ENOTDIR -> "permission_denied"
        OsConstants.EEXIST, OsConstants.ENOTEMPTY, OsConstants.EISDIR -> "conflict"
        OsConstants.ENOSPC -> "insufficient_space"
        else -> "io_error"
    })
} catch (failure: WorkspaceFailure) {
    throw failure
} catch (_: IOException) {
    throw WorkspaceFailure("io_error")
} catch (_: SecurityException) {
    throw WorkspaceFailure("permission_denied")
}

internal fun StructStat.sameNode(other: StructStat): Boolean = st_dev == other.st_dev && st_ino == other.st_ino

/** The proc anchor is valid only while this exact ParcelFileDescriptor remains owned. */
internal class WorkspaceFd private constructor(private val owned: ParcelFileDescriptor) : Closeable {
    private var identity: WorkspaceNode? = null
    val fd: FileDescriptor get() = owned.fileDescriptor
    val anchor: String get() = "/proc/self/fd/${owned.fd}"
    fun stat(): StructStat = fileCall { Os.fstat(fd) }
    fun duplicate(): ParcelFileDescriptor = fileCall { ParcelFileDescriptor.dup(fd) }
    fun duplicateDirectory(device: Long, inode: Long, mountId: Long): ParcelFileDescriptor {
        val copy = take(duplicate())
        try {
            if (!OsConstants.S_ISDIR(copy.stat().st_mode)) throw WorkspaceFailure("permission_denied")
            verifyPinnedRoot(copy, device, inode, mountId)
            return copy.owned
        } catch (failure: Throwable) {
            copy.close()
            throw failure
        }
    }
    fun node(): WorkspaceNode = identity ?: stat().node().also { identity = it }
    val mountId: Long by lazy {
        try {
            // fdinfo is kernel-generated. Regular files/directories have a small fixed header.
            val bytes = ByteArray(4096)
            val count = FileInputStream("/proc/self/fdinfo/${owned.fd}").use { it.read(bytes) }
            if (count <= 0) throw WorkspaceFailure("capability_unavailable")
            bytes.decodeToString(0, count).lineSequence().firstOrNull { it.startsWith("mnt_id:") }
                ?.substringAfter(':')?.trim()?.toLongOrNull() ?: throw WorkspaceFailure("capability_unavailable")
        } catch (_: IOException) {
            throw WorkspaceFailure("capability_unavailable")
        }
    }

    fun requireSameMount(parent: WorkspaceFd) {
        if (mountId != parent.mountId || stat().st_dev != parent.stat().st_dev) throw WorkspaceFailure("permission_denied")
    }

    fun openPinnedReadable(): WorkspaceFd {
        val reader = own(anchor, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or closeOnExec(), 0)
        try {
            if (!stat().sameNode(reader.stat())) throw WorkspaceFailure("conflict")
            return reader
        } catch (failure: Throwable) {
            reader.close()
            throw failure
        }
    }

    override fun close() = owned.close()

    companion object {
        private fun closeOnExec(): Int = FsPlatformRules.closeOnExecFlagForNoFollow(OsConstants.O_NOFOLLOW)
            ?: throw WorkspaceFailure("capability_unavailable")

        fun open(path: String, flags: Int, directory: Boolean = false, mode: Int = 0): WorkspaceFd {
            val noFollow = OsConstants.O_NOFOLLOW
            val directoryFlag = if (directory) FsPlatformRules.directoryFlagForNoFollow(noFollow)
                ?: throw WorkspaceFailure("capability_unavailable") else 0
            return own(path, flags or noFollow or OsConstants.O_NONBLOCK or closeOnExec() or directoryFlag, mode)
        }

        private fun own(path: String, flags: Int, mode: Int): WorkspaceFd = fileCall {
            val raw = Os.open(path, flags, mode)
            take(pinDirectoryDescriptor(raw, { ParcelFileDescriptor.dup(it) }, Os::close))
        }

        /** Takes ownership even when the kernel cannot establish the descriptor's identity. */
        fun take(descriptor: ParcelFileDescriptor): WorkspaceFd {
            val result = WorkspaceFd(descriptor)
            try {
                val actual = result.stat()
                if (!actual.sameNode(fileCall { Os.stat(result.anchor) })) throw WorkspaceFailure("capability_unavailable")
                result.identity = actual.node()
                return result
            } catch (failure: Throwable) {
                result.close()
                throw failure
            }
        }
    }
}

/** Transfers acquired owners together. Close every fd/lease even when another close fails. */
internal class WorkspaceResources : Closeable {
    private val acquired = ArrayList<Closeable>()
    fun <T : Closeable> own(resource: T): T = resource.also { acquired.add(it) }

    override fun close() {
        var first: Exception? = null
        for (owner in acquired.asReversed()) {
            try { owner.close() } catch (failure: Exception) {
                if (first == null) first = failure else first.addSuppressed(failure)
            }
        }
        acquired.clear()
        first?.let { throw it }
    }
}

internal fun mkdirIfMissing(path: String): Boolean {
    try { Os.mkdir(path, 448) } catch (failure: ErrnoException) {
        if (failure.errno != OsConstants.EEXIST) throw failure
        return false
    }
    return true
}

/** Every untrusted component is opened no-follow relative to its live parent descriptor. */
internal class DirectoryWalk(
    private val base: File,
    private val configured: List<String>,
    private val descendants: List<String>,
    private val check: () -> Unit,
    private val trustedMountPrefix: Int = 0,
    private val verifyRoot: (WorkspaceFd) -> Unit = {},
    private val authorizeCreation: (() -> Unit) -> Unit = { it() },
    private val openBase: () -> WorkspaceFd = { WorkspaceFd.open(base.path, OsConstants.O_RDONLY, directory = true) }
) {
    private var directories: Set<WorkspaceNode> = emptySet()

    fun identity(parent: WorkspaceFd, name: String, leaf: WorkspaceFd?) =
        WorkspaceIdentity(parent.stat().node(), name, leaf?.stat()?.node(), directories)

    fun open(create: Boolean): WorkspaceFd = fileCall {
        check()
        var current = openBase()
        try {
            if (configured.isEmpty()) verifyRoot(current)
            val nodes = mutableSetOf(current.stat().node())
            for ((index, name) in (configured + descendants).withIndex()) {
                check()
                val path = "${current.anchor}/$name"
                if (create && index >= configured.size) {
                    val before = descendants.take(index - configured.size)
                    var created = false
                    authorizeCreation {
                        check()
                        DirectoryWalk(base, configured, before, check, trustedMountPrefix, verifyRoot,
                            authorizeCreation, openBase).verify(current)
                        created = mkdirIfMissing(path)
                    }
                    if (created) Os.fsync(current.fd)
                }
                val child = WorkspaceFd.open(path, OsConstants.O_RDONLY, directory = true)
                try {
                    if (index >= trustedMountPrefix) child.requireSameMount(current)
                    if (index + 1 == configured.size) verifyRoot(child)
                } catch (failure: Throwable) {
                    child.close()
                    throw failure
                }
                current.close()
                current = child
                nodes.add(current.stat().node())
            }
            directories = nodes
            current
        } catch (failure: Throwable) {
            current.close()
            throw failure
        }
    }

    fun verify(current: WorkspaceFd) = open(false).use { fresh ->
        if (!fresh.stat().sameNode(current.stat()) || fresh.mountId != current.mountId) throw WorkspaceFailure("conflict")
    }
}

internal fun openLeaf(parent: WorkspaceFd, name: String, allowDirectory: Boolean = false, read: Boolean = true): WorkspaceFd? {
    val path = "${parent.anchor}/$name"
    val initial = try { Os.lstat(path) } catch (failure: ErrnoException) {
        if (failure.errno == OsConstants.ENOENT) return null
        fileCall { throw failure }
    }
    val isDirectory = OsConstants.S_ISDIR(initial.st_mode)
    if (!(isDirectory && allowDirectory) && !(OsConstants.S_ISREG(initial.st_mode) && initial.st_nlink == 1L)) {
        throw WorkspaceFailure("permission_denied")
    }
    // O_PATH is 010000000 on all Android NDK 27 supported ABIs. fstat the pinned inode
    // before opening it for IO, even if a device node replaces the name after lstat.
    val pinned = WorkspaceFd.open(path, 2097152)
    try {
        pinned.requireSameMount(parent)
        val opened = pinned.stat()
        if (!initial.sameNode(opened) || (!isDirectory && opened.st_nlink != 1L)) throw WorkspaceFailure("conflict")
    } catch (failure: Throwable) {
        pinned.close()
        throw failure
    }
    return if (read) pinDirectoryDescriptor(pinned, WorkspaceFd::openPinnedReadable, WorkspaceFd::close) else pinned
}

internal fun preserveAttributes(original: WorkspaceFd?, before: StructStat?, stage: WorkspaceFd, mode: Int?,
                                newOwner: StructStat? = null) = fileCall {
    val desiredMode = mode ?: before?.let { it.st_mode and 511 } ?: 384
    val staged = stage.stat()
    val owner = before ?: newOwner
    if (owner != null && (staged.st_uid != owner.st_uid || staged.st_gid != owner.st_gid)) {
        Os.fchown(stage.fd, owner.st_uid, owner.st_gid)
    }
    if (staged.st_mode and 4095 != desiredMode || before != null) Os.fchmod(stage.fd, desiredMode)
    val actual = stage.stat()
    if (actual.st_mode and 4095 != desiredMode ||
        (owner != null && (actual.st_uid != owner.st_uid || actual.st_gid != owner.st_gid))) {
        throw WorkspaceFailure("capability_unavailable")
    }
    if (original != null) {
        if (Build.VERSION.SDK_INT < 26) throw WorkspaceFailure("capability_unavailable")
        WorkspaceContexts.preserve(original, stage)
    }
}

@RequiresApi(26)
private object WorkspaceContexts {
    fun preserve(original: WorkspaceFd, stage: WorkspaceFd) {
        val context = label(original)
        if (context.contentEquals(label(stage))) return
        if (context == null) throw WorkspaceFailure("capability_unavailable")
        Os.setxattr(stage.anchor, "security.selinux", context, 0)
        if (!context.contentEquals(label(stage))) throw WorkspaceFailure("capability_unavailable")
    }

    private fun label(file: WorkspaceFd): ByteArray? = try {
        Os.getxattr(file.anchor, "security.selinux")
    } catch (failure: ErrnoException) {
        if (failure.errno != OsConstants.EOPNOTSUPP && failure.errno != OsConstants.ENODATA) throw failure
        null
    }
}
