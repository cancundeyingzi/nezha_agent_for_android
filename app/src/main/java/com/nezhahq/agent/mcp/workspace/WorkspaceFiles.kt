package com.nezhahq.agent.mcp.workspace

import android.os.Environment
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.nezhahq.agent.core.mcp.McpFsPath
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

data class WorkspaceReceipt(val size: Long, val sha256: String)

class WorkspaceRootPin private constructor(private val anchor: WorkspaceFd, val path: String,
                                           private val walk: DirectoryWalk) : Closeable {
    private val stat = anchor.stat()
    val device: Long = stat.st_dev
    val inode: Long = stat.st_ino
    val mountId: Long = anchor.mountId
    private var closed = false

    @Synchronized fun verifyLocation() {
        if (closed) throw WorkspaceFailure("permission_denied")
        walk.verify(anchor)
    }

    @Synchronized fun duplicateDescriptor(): ParcelFileDescriptor {
        verifyLocation()
        return anchor.duplicateDirectory(device, inode, mountId)
    }

    @Synchronized override fun close() {
        if (!closed) { closed = true; anchor.close() }
    }

    internal companion object {
        fun open(walk: DirectoryWalk, path: String): WorkspaceRootPin {
            val directory = walk.open(false)
            try { return WorkspaceRootPin(directory, path, walk) }
            catch (failure: Throwable) { directory.close(); throw failure }
        }
    }
}

/** root is local configuration. privateWorkspace, when supplied, is an app-owned dedicated directory. */
class WorkspaceFiles(private val root: File, private val privateWorkspace: File? = null,
                     private val authorizeCreation: (() -> Unit) -> Unit = { it() }) {
    private data class Target(val walk: DirectoryWalk, val path: String, val name: String)

    private fun target(path: String, check: () -> Unit = {}): Target {
        val configured = root.path
        if (!root.isAbsolute || McpFsPath.cleanAbsolute(configured) != configured) throw WorkspaceFailure("permission_denied")
        val names = relativeComponents(path, configured)
        val base: File
        val relativeRoot: List<String>
        if (privateWorkspace != null && (root == privateWorkspace || configured.startsWith("${privateWorkspace.path}/"))) {
            base = privateWorkspace
            relativeRoot = if (root == base) emptyList() else relativeComponents(configured, base.path)
        } else {
            base = Environment.getExternalStorageDirectory()
            relativeRoot = relativeComponents(configured, base.path)
            if (relativeRoot.first().equals("Android", ignoreCase = true)) throw WorkspaceFailure("permission_denied")
        }
        val walk = DirectoryWalk(base, relativeRoot, names.dropLast(1), check, authorizeCreation = authorizeCreation)
        // Canonicalize only the trusted base, whose spelling may vary by Android user.
        val leasePath = (listOf(fileCall { base.canonicalPath }) + relativeRoot + names).joinToString("/")
        return Target(walk, leasePath, names.last())
    }

    private fun journal(recoverPrivileged: ((WorkspaceStageJournal.Record) -> Unit)? = null): WorkspaceStageJournal {
        val trusted = privateWorkspace ?: throw WorkspaceFailure("capability_unavailable")
        return WorkspaceStageJournal(trusted) { record ->
            val location = WorkspaceFiles(File(record.root), trusted).target(record.target)
            location.walk.open(false).use { parent ->
                val identity = parent.stat()
                if (identity.st_dev != record.parentDev || identity.st_ino != record.parentIno) throw WorkspaceFailure("conflict")
                val owned = openLeaf(parent, record.name, read = false)
                if (owned == null) {
                    // A previous unlink/rename may have succeeded before its directory sync failed.
                    fileCall { Os.fsync(parent.fd) }
                    return@use
                }
                owned.use {
                    val stat = it.stat()
                    if (record.stageIno == 0L || record.stageDev != stat.st_dev || record.stageIno != stat.st_ino ||
                        (stat.st_uid != (record.stageUid.takeIf { it >= 0 } ?: Os.getuid()) &&
                            stat.st_uid != record.replacementUid)) throw WorkspaceFailure("conflict")
                    val name = "${parent.anchor}/${record.name}"
                    location.walk.verify(parent)
                    requireNamed(name, it)
                    try {
                        fileCall { Os.remove(name) }
                    } catch (failure: WorkspaceFailure) {
                        if (failure.message != "permission_denied" || record.stageUid !in setOf(0, 2000) ||
                            record.root != root.path || recoverPrivileged == null) throw failure
                        recoverPrivileged(record)
                        openLeaf(parent, record.name, read = false)?.use { throw WorkspaceFailure("conflict") }
                    }
                    fileCall { Os.fsync(parent.fd) }
                }
            }
        }
    }

    fun recoverStaging() = journal().recoverStale()

    /** Held by the parent for the lifetime of a read-only helper session. */
    fun pinDownloadRoot(check: () -> Unit = {}): WorkspaceRootPin {
        val components = sharedRootComponents(root.path)
        val base = Environment.getExternalStorageDirectory()
        if (base.path != "/" + components.take(3).joinToString("/")) throw WorkspaceFailure("permission_denied")
        return WorkspaceRootPin.open(DirectoryWalk(base, components.drop(3), emptyList(), check), root.path)
    }

    internal fun preparePrivilegedUpload(path: String, size: Long, createDirs: Boolean, check: () -> Unit,
                                         verifyRoot: (WorkspaceRootPin) -> Unit,
                                         recover: (WorkspaceRootPin, WorkspaceStageJournal.Record) -> Unit): WorkspaceMutationPin {
        if (size !in 0..MAX_WORKSPACE_BYTES) throw WorkspaceFailure("invalid_argument")
        return prepareMutation(path, size, createDirs, check, verifyRoot, recover)
    }

    fun preparePrivilegedDelete(path: String, check: () -> Unit, verifyRoot: (WorkspaceRootPin) -> Unit): WorkspaceMutationPin =
        prepareMutation(path, null, false, check, verifyRoot, null)

    private fun prepareMutation(path: String, size: Long?, createDirs: Boolean, check: () -> Unit,
                                verifyRoot: (WorkspaceRootPin) -> Unit,
                                recover: ((WorkspaceRootPin, WorkspaceStageJournal.Record) -> Unit)?): WorkspaceMutationPin {
        val selected = WorkspaceMutationRoot.parent(root.path, privateWorkspace)
        val names = relativeComponents(path, root.path)
        val resources = WorkspaceResources()
        try {
            check()
            val appUid = Os.getuid()
            // A final permit is single-use. Rechecking its pinned name after that permit was
            // consumed must verify filesystem identity without trying to claim the task again.
            val rootWalk = selected.walk(emptyList(), {}, {
                if (selected.dedicated && it.stat().st_uid != appUid) throw WorkspaceFailure("permission_denied")
            })
            val pin = resources.own(WorkspaceRootPin.open(rootWalk, root.path))
            check()
            val walk = selected.walk(names.dropLast(1), check, {
                verifyPinnedRoot(it, pin.device, pin.inode, pin.mountId)
                if (selected.dedicated && it.stat().st_uid != appUid) throw WorkspaceFailure("conflict")
            }, authorizeCreation)
            val lease = resources.own(WorkspaceFileCoordinator.acquire(target(path).path))
            verifyRoot(pin)
            check()
            val parent = resources.own(walk.open(createDirs))
            val previous = openLeaf(parent, names.last(), allowDirectory = size == null, read = false)?.let(resources::own)
            lease.bind(walk.identity(parent, names.last(), previous))
            if (size == null && previous == null) throw WorkspaceFailure("not_found")
            val previousStat = previous?.stat()
            val newOwnerUid = if (size != null && previous == null && selected.dedicated) appUid else -1
            val stage = size?.let {
                reserveSpace(parent, it, resources)
                walk.verify(parent)
                val finalUid = previousStat?.st_uid ?: newOwnerUid
                val registry = journal(recover?.let { rpc -> { record -> check(); rpc(pin, record) } })
                WorkspaceStageReservation(parent, walk, root.path, path, finalUid, registry, resources)
            }
            return WorkspaceMutationPin(pin, previousStat, newOwnerUid, stage, resources)
        } catch (failure: Throwable) {
            try { resources.close() } catch (close: Exception) { failure.addSuppressed(close) }
            throw failure
        }
    }

    fun openUpload(path: String, size: Long, mode: Int? = null, createDirs: Boolean = false,
                   ifMatchSha256: String? = null, check: () -> Unit = {}): WorkspaceUpload {
        if (size !in 0..MAX_WORKSPACE_BYTES || (mode != null && mode !in 0..511)) throw WorkspaceFailure("invalid_argument")
        val target = target(path, check)
        val resources = WorkspaceResources()
        try {
            val lease = resources.own(WorkspaceFileCoordinator.acquire(target.path))
            val parent = resources.own(target.walk.open(createDirs))
            val previous = openLeaf(parent, target.name, read = ifMatchSha256 != null)?.let(resources::own)
            lease.bind(target.walk.identity(parent, target.name, previous))
            verifyMatch(previous, ifMatchSha256, check)
            // The stage must inherit the original MAC label, ownership and mode before publication.
            if (previous != null && android.os.Build.VERSION.SDK_INT < 26) throw WorkspaceFailure("capability_unavailable")
            reserveSpace(parent, size, resources)
            check()
            target.walk.verify(parent)
            return WorkspaceUpload.start(parent, previous, target.walk, target.name, size, mode, ifMatchSha256,
                check, resources, journal(), root.path, path)
        } catch (failure: Throwable) {
            try { resources.close() } catch (close: Exception) { failure.addSuppressed(close) }
            throw failure
        }
    }

    fun openDownload(path: String, check: () -> Unit = {}): WorkspaceDownload {
        val target = target(path, check)
        return openDownload(target.walk, target.name, check)
    }

    fun delete(path: String, recursive: Boolean = false, claim: (() -> Unit) -> Unit): Int {
        return delete(path, recursive, {}, claim)
    }

    fun delete(path: String, recursive: Boolean, check: () -> Unit, claim: (() -> Unit) -> Unit,
               completeClaim: (() -> Unit) -> Unit = claim): Int {
        val isPrivate = privateWorkspace != null && (root == privateWorkspace || root.path.startsWith("${privateWorkspace.path}/"))
        if (recursive && (!isPrivate || android.os.Build.VERSION.SDK_INT < 26)) throw WorkspaceFailure("capability_unavailable")
        val target = target(path, check)
        WorkspaceFileCoordinator.acquire(target.path).use { lease ->
            return deleteTarget(target.walk, target.name, recursive, check, claim, completeClaim) { parent, leaf ->
                lease.bind(target.walk.identity(parent, target.name, leaf))
            }
        }
    }

    companion object {
        internal fun verifyMutationRoot(rootPath: String, device: Long, inode: Long, mountId: Long, check: () -> Unit,
                                        transferred: WorkspaceTransferredRoot? = null) {
            WorkspaceMutationRoot.helper(rootPath).pinnedWalk(rootPath, device, inode, mountId, emptyList(), transferred,
                check).open(false).close()
        }

        internal fun recoverPinnedStage(rootPath: String, device: Long, inode: Long, mountId: Long, path: String,
                                        stageName: String, parentDevice: Long, parentInode: Long, stageDevice: Long,
                                        stageInode: Long, stageUid: Int, replacementUid: Int, check: () -> Unit,
                                        transferred: WorkspaceTransferredRoot? = null) {
            if (!isWorkspaceStageName(stageName) || stageUid !in setOf(0, 2000) || replacementUid < -1 ||
                parentDevice != device || stageDevice != device || stageInode <= 0 || parentInode <= 0) {
                throw WorkspaceFailure("permission_denied")
            }
            val names = relativeComponents(path, rootPath)
            val walk = WorkspaceMutationRoot.helper(rootPath).pinnedWalk(rootPath, device, inode, mountId,
                names.dropLast(1), transferred, check)
            walk.open(false).use { parent ->
                val directory = parent.stat()
                if (directory.st_dev != parentDevice || directory.st_ino != parentInode) throw WorkspaceFailure("conflict")
                val leaf = openLeaf(parent, stageName, read = false)
                if (leaf == null) {
                    fileCall { Os.fsync(parent.fd) }
                    return
                }
                leaf.use {
                    val stat = it.stat()
                    if (stat.st_dev != stageDevice || stat.st_ino != stageInode ||
                        (stat.st_uid != stageUid && stat.st_uid != replacementUid)) throw WorkspaceFailure("conflict")
                    check()
                    walk.verify(parent)
                    removeOwnedStage(parent, stageName, it)
                }
            }
        }

        fun openPinnedUpload(rootPath: String, device: Long, inode: Long, mountId: Long, path: String, size: Long,
                             mode: Int?, ifMatchSha256: String?, stageName: String, targetDevice: Long,
                             targetInode: Long, targetUid: Int, newOwnerUid: Int, check: () -> Unit,
                             onStage: (Long, Long, Int) -> Unit, transferred: WorkspaceTransferredRoot? = null): WorkspaceUpload {
            if (size !in 0..MAX_WORKSPACE_BYTES || mode != null && mode !in 0..511 || !isWorkspaceStageName(stageName)) {
                throw WorkspaceFailure("invalid_argument")
            }
            val names = relativeComponents(path, rootPath)
            val root = WorkspaceMutationRoot.helper(rootPath)
            if (newOwnerUid < -1 || (root.dedicated && targetInode == 0L) != (newOwnerUid >= 0)) {
                throw WorkspaceFailure("permission_denied")
            }
            var newOwner: StructStat? = null
            val walk = root.pinnedWalk(rootPath, device, inode, mountId, names.dropLast(1), transferred, check) {
                if (newOwnerUid >= 0) {
                    val owner = it.stat()
                    if (owner.st_uid != newOwnerUid) throw WorkspaceFailure("conflict")
                    newOwner = owner
                }
            }
            val resources = WorkspaceResources()
            try {
                val parent = resources.own(walk.open(false))
                val previous = openLeaf(parent, names.last(), read = ifMatchSha256 != null)?.let(resources::own)
                verifyPinnedLeaf(previous, targetDevice, targetInode, targetUid)
                verifyMatch(previous, ifMatchSha256, check)
                if (previous != null && android.os.Build.VERSION.SDK_INT < 26) throw WorkspaceFailure("capability_unavailable")
                walk.verify(parent)
                val stage = resources.own(WorkspaceFd.open("${parent.anchor}/$stageName",
                    OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL, mode = 384))
                try {
                    val stat = stage.stat()
                    if (stat.st_mode and 4095 != 384 || !OsConstants.S_ISREG(stat.st_mode) ||
                        stat.st_nlink != 1L || stat.st_uid != Os.getuid()) throw WorkspaceFailure("capability_unavailable")
                    onStage(stat.st_dev, stat.st_ino, stat.st_uid)
                    return WorkspaceUpload.attach(parent, previous, walk, names.last(), stage, stageName, size,
                        mode, ifMatchSha256, check, resources, targetUid, newOwner)
                } catch (failure: Throwable) {
                    try { removeOwnedStage(parent, stageName, stage) } catch (close: Exception) { failure.addSuppressed(close) }
                    throw failure
                }
            } catch (failure: Throwable) {
                try { resources.close() } catch (close: Exception) { failure.addSuppressed(close) }
                throw failure
            }
        }

        fun deletePinned(rootPath: String, device: Long, inode: Long, mountId: Long, path: String, recursive: Boolean,
                         targetDevice: Long, targetInode: Long, targetUid: Int, check: () -> Unit, claim: (() -> Unit) -> Unit,
                         completeClaim: (() -> Unit) -> Unit, transferred: WorkspaceTransferredRoot? = null): Int {
            val root = WorkspaceMutationRoot.helper(rootPath)
            if (recursive && (!root.dedicated || android.os.Build.VERSION.SDK_INT < 26)) throw WorkspaceFailure("capability_unavailable")
            val names = relativeComponents(path, rootPath)
            val walk = root.pinnedWalk(rootPath, device, inode, mountId, names.dropLast(1), transferred, check)
            return deleteTarget(walk, names.last(), recursive, check, claim, completeClaim) { _, leaf ->
                verifyPinnedLeaf(leaf, targetDevice, targetInode, targetUid)
            }
        }

        private fun deleteTarget(walk: DirectoryWalk, name: String, recursive: Boolean, check: () -> Unit,
                                 claim: (() -> Unit) -> Unit, complete: (() -> Unit) -> Unit,
                                 validate: (WorkspaceFd, WorkspaceFd) -> Unit): Int {
            walk.open(false).use { parent ->
                val file = openLeaf(parent, name, allowDirectory = true, read = false) ?: throw WorkspaceFailure("not_found")
                file.use {
                    validate(parent, file)
                    if (recursive && OsConstants.S_ISDIR(file.stat().st_mode)) {
                        if (android.os.Build.VERSION.SDK_INT < 26) throw WorkspaceFailure("capability_unavailable")
                        return file.openPinnedReadable().use { directory ->
                            WorkspaceTreeDelete(walk, parent, directory, name, check).execute(claim, complete)
                        }
                    }
                    var removed = false
                    complete {
                        walk.verify(parent)
                        val anchored = "${parent.anchor}/$name"
                        requireNamed(anchored, file)
                        fileCall { Os.remove(anchored) }
                        removed = true
                    }
                    if (!removed) throw WorkspaceFailure("permission_denied")
                    syncCommitted(parent, deleted = 1)
                }
            }
            return 1
        }

        private fun reserveSpace(parent: WorkspaceFd, size: Long, resources: WorkspaceResources) {
            val disk = fileCall { Os.fstatvfs(parent.fd) }
            resources.own(WorkspaceFileCoordinator.reserveSpace(parent.stat().st_dev, size,
                availableBytes(disk.f_frsize, disk.f_bavail)))
        }
        /** For the read-only helper. Its mount namespace must prove it resolves the parent's pinned root. */
        fun openPinnedDownload(rootPath: String, device: Long, inode: Long, mountId: Long, path: String,
                               check: () -> Unit = {}): WorkspaceDownload {
            val configured = sharedRootComponents(rootPath)
            val names = relativeComponents(path, rootPath)
            val walk = DirectoryWalk(File("/"), configured, names.dropLast(1), check,
                trustedMountPrefix = 3, verifyRoot = { selected ->
                    val stat = selected.stat()
                    if (stat.st_dev != device || stat.st_ino != inode || selected.mountId != mountId) {
                        throw WorkspaceFailure("capability_unavailable")
                    }
                })
            return openDownload(walk, names.last(), check)
        }

        internal fun sharedRootComponents(path: String): List<String> {
            if (!path.startsWith('/') || path.length > 4096 || '\u0000' in path || McpFsPath.cleanAbsolute(path) != path) {
                throw WorkspaceFailure("permission_denied")
            }
            val parts = path.drop(1).split('/')
            if (parts.size !in 4..64 || parts[0] != "storage" || parts[1] != "emulated" ||
                parts[2].toIntOrNull()?.takeIf { it >= 0 }?.toString() != parts[2] ||
                parts[3].equals("Android", ignoreCase = true) || parts.any { it.startsWith(STAGE_PREFIX, ignoreCase = true) }) {
                throw WorkspaceFailure("permission_denied")
            }
            return parts
        }

        private fun openDownload(walk: DirectoryWalk, name: String, check: () -> Unit): WorkspaceDownload =
            walk.open(false).use { parent ->
                val file = openLeaf(parent, name) ?: throw WorkspaceFailure("not_found")
                try {
                    val size = file.stat().st_size
                    if (size !in 0..MAX_WORKSPACE_BYTES) throw WorkspaceFailure("file_too_large")
                    WorkspaceDownload(file, size, check)
                } catch (failure: Throwable) {
                    file.close()
                    throw failure
                }
            }
    }
}

internal fun requireNamed(path: String, file: WorkspaceFd) = fileCall {
    if (file.node() != Os.lstat(path).node()) throw WorkspaceFailure("conflict")
}

internal fun syncCommitted(parent: WorkspaceFd, deleted: Int = 0) {
    try { Os.fsync(parent.fd) } catch (_: Exception) { throw WorkspaceFailure("commit_unconfirmed", deleted) }
}

internal fun verifyMatch(file: WorkspaceFd?, expected: String?, check: () -> Unit) {
    if (expected == null) return
    if (file == null) throw WorkspaceFailure("conflict")
    val before = file.stat()
    val digest = MessageDigest.getInstance("SHA-256")
    var offset = 0L
    val buffer = ByteArray(64 * 1024)
    while (offset < before.st_size) {
        check()
        val length = minOf(buffer.size.toLong(), before.st_size - offset).toInt()
        val count = fileCall { Os.pread(file.fd, buffer, 0, length, offset) }
        if (count <= 0) throw WorkspaceFailure("conflict")
        digest.update(buffer, 0, count)
        offset += count
    }
    if (!unchanged(before, file.stat()) || digest.hex() != expected) throw WorkspaceFailure("conflict")
}

internal fun unchanged(first: StructStat, last: StructStat): Boolean =
    first.sameNode(last) && first.st_size == last.st_size && first.st_ctime == last.st_ctime &&
        first.st_mtime == last.st_mtime && first.st_mode == last.st_mode &&
        first.st_gid == last.st_gid && first.st_uid == last.st_uid && first.st_nlink == last.st_nlink &&
        (android.os.Build.VERSION.SDK_INT < 27 || (first.st_ctim == last.st_ctim && first.st_mtim == last.st_mtim))

internal fun MessageDigest.hex(): String = digest().joinToString("") { byte ->
    val value = byte.toInt() and 255
    "${"0123456789abcdef"[value ushr 4]}${"0123456789abcdef"[value and 15]}"
}

class WorkspaceDownload internal constructor(private val file: WorkspaceFd, val size: Long, private val check: () -> Unit) : Closeable {
    private var offset = 0L

    /** EOF is returned only after the original length and the extra EOF probe both agree. */
    fun read(buffer: ByteArray): Int {
        check()
        require(buffer.isNotEmpty())
        if (offset == size) {
            val extra = fileCall { Os.pread(file.fd, buffer, 0, 1, offset) }
            if (extra > 0 || file.stat().st_size != size) throw WorkspaceFailure("conflict")
            return -1
        }
        val count = fileCall { Os.pread(file.fd, buffer, 0, minOf(buffer.size.toLong(), size - offset).toInt(), offset) }
        if (count <= 0) throw WorkspaceFailure("conflict")
        offset += count
        return count
    }

    override fun close() = file.close()
}
