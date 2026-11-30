package com.nezhahq.agent.mcp.workspace

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.Closeable
import java.security.MessageDigest
import java.util.UUID

/** Each handle has one IO owner and is always closed in that owner's finally/use block. */
class WorkspaceUpload private constructor(
    private val parent: WorkspaceFd,
    private val previous: WorkspaceFd?,
    private val walk: DirectoryWalk,
    private val name: String,
    private val stage: WorkspaceFd,
    private val stageName: String,
    private val size: Long,
    private val mode: Int?,
    private val ifMatch: String?,
    private val check: () -> Unit,
    private val resources: WorkspaceResources,
    private val ownedStage: WorkspaceOwnedStage?,
    private val expectedUid: Int,
    private val newOwner: StructStat? = null
) : Closeable {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var count = 0L
    private var committed = false
    private var durable = false
    private var finished = false
    private var closed = false

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        check()
        if (closed || finished) throw WorkspaceFailure("conflict")
        if (offset !in 0..bytes.size || length !in 0..bytes.size - offset || length > size - count) {
            finished = true
            throw WorkspaceFailure("invalid_argument")
        }
        var written = 0
        while (written < length) {
            check()
            val step = minOf(length - written, 64 * 1024)
            val n = fileCall { Os.write(stage.fd, bytes, offset + written, step) }
            if (n <= 0) throw WorkspaceFailure("io_error")
            digest.update(bytes, offset + written, n)
            written += n
            count += n
        }
    }

    fun commit(expectedSha256: String? = null, claim: (() -> Unit) -> Unit): WorkspaceReceipt {
        check()
        if (closed || finished) throw WorkspaceFailure("conflict")
        finished = true
        if (count != size || stage.stat().st_size != size) throw WorkspaceFailure("conflict")
        val hash = digest.hex()
        if (expectedSha256 != null && expectedSha256 != hash) throw WorkspaceFailure("conflict")
        walk.verify(parent)
        val target = "${parent.anchor}/$name"
        val staged = "${parent.anchor}/$stageName"
        openLeaf(parent, name, read = ifMatch != null).use { current ->
            if ((previous == null) != (current == null) ||
                (current != null && previous != null && !previous.stat().sameNode(current.stat()))) {
                throw WorkspaceFailure("conflict")
            }
            val original = current?.stat()
            if ((original?.st_uid ?: -1) != expectedUid) throw WorkspaceFailure("conflict")
            verifyMatch(current, ifMatch, check)
            val privateStage = stage.stat()
            preserveAttributes(current, original, stage, mode, newOwner)
            fileCall { Os.fsync(stage.fd) }
            val stagedBeforeClaim = stage.stat()
            if (stagedBeforeClaim.st_nlink != 1L || stagedBeforeClaim.st_size != size ||
                stagedBeforeClaim.st_mtime != privateStage.st_mtime || (android.os.Build.VERSION.SDK_INT >= 27 &&
                    stagedBeforeClaim.st_mtim != privateStage.st_mtim)) throw WorkspaceFailure("conflict")
            check()
            claim {
                walk.verify(parent)
                requireNamed(staged, stage)
                if (!unchanged(stagedBeforeClaim, stage.stat())) throw WorkspaceFailure("conflict")
                val fresh = try { Os.lstat(target) } catch (failure: ErrnoException) {
                    if (failure.errno != OsConstants.ENOENT) fileCall { throw failure }
                    null
                }
                if ((original == null) != (fresh == null) || (original != null && fresh != null && !unchanged(original, fresh))) {
                    throw WorkspaceFailure("conflict")
                }
                fileCall { Os.rename(staged, target) }
                committed = true
            }
        }
        if (!committed) throw WorkspaceFailure("permission_denied")
        syncCommitted(parent)
        durable = true
        return WorkspaceReceipt(size, hash)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            ownedStage?.release(committed, durable)
            if (ownedStage == null && !committed) removeOwnedStage(parent, stageName, stage)
        } finally {
            resources.close()
        }
    }

    internal companion object {
        fun start(parent: WorkspaceFd, previous: WorkspaceFd?, walk: DirectoryWalk, name: String, size: Long,
                  mode: Int?, ifMatch: String?, check: () -> Unit, resources: WorkspaceResources,
                  journal: WorkspaceStageJournal, root: String, path: String): WorkspaceUpload {
            val stage = WorkspaceOwnedStage.create(parent, resources, journal, root, path, previous)
            return WorkspaceUpload(parent, previous, walk, name, stage.fd, stage.name, size, mode, ifMatch, check,
                resources, stage, stage.replacementUid)
        }

        fun attach(parent: WorkspaceFd, previous: WorkspaceFd?, walk: DirectoryWalk, name: String,
                   stage: WorkspaceFd, stageName: String, size: Long, mode: Int?, ifMatch: String?,
                   check: () -> Unit, resources: WorkspaceResources, targetUid: Int, newOwner: StructStat?) =
            WorkspaceUpload(parent, previous, walk, name, stage, stageName, size, mode, ifMatch, check,
                resources, null, targetUid, newOwner)
    }
}

/** Ordinary application-mode upload whose process owns both the journal and the inode. */
internal class WorkspaceOwnedStage private constructor(
    private val parent: WorkspaceFd, val name: String, val fd: WorkspaceFd,
    private val ticket: WorkspaceStageJournal.Ticket, val replacementUid: Int
) {
    fun release(committed: Boolean = false, durable: Boolean = false) {
        if (!committed) removeOwnedStage(parent, name, fd)
        if (!committed || durable) runCatching { ticket.clear() }
    }

    companion object {
        fun create(parent: WorkspaceFd, resources: WorkspaceResources, journal: WorkspaceStageJournal,
                   root: String, path: String, previous: WorkspaceFd?): WorkspaceOwnedStage {
            val name = STAGE_PREFIX + UUID.randomUUID()
            val directory = parent.stat()
            val record = WorkspaceStageJournal.Record(root, path, name, directory.st_dev, directory.st_ino,
                replacementUid = previous?.stat()?.st_uid ?: -1)
            val ticket = resources.own(journal.prepare(record))
            val stage = resources.own(WorkspaceFd.open("${parent.anchor}/$name",
                OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY, mode = 384))
            try {
                val stat = stage.stat()
                if (stat.st_mode and 4095 != 384 || !OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L ||
                    stat.st_uid != Os.getuid()) throw WorkspaceFailure("capability_unavailable")
                ticket.write(record.copy(stageDev = stat.st_dev, stageIno = stat.st_ino))
                return WorkspaceOwnedStage(parent, name, stage, ticket, record.replacementUid)
            } catch (failure: Throwable) {
                removeOwnedStage(parent, name, stage)
                throw failure
            }
        }
    }
}

internal fun removeOwnedStage(parent: WorkspaceFd, name: String, stage: WorkspaceFd) {
    val path = "${parent.anchor}/$name"
    fileCall {
        val actual = try { Os.lstat(path) } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.ENOENT) {
                Os.fsync(parent.fd)
                return
            }
            throw failure
        }
        if (!stage.stat().sameNode(actual)) throw WorkspaceFailure("conflict")
        Os.remove(path)
        Os.fsync(parent.fd)
    }
}
