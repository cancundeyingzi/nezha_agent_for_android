package com.nezhahq.agent.mcp.workspace

import android.os.Environment
import android.system.Os
import android.system.StructStat
import com.nezhahq.agent.BuildConfig
import com.nezhahq.agent.core.mcp.McpFsPath
import java.io.Closeable
import java.io.File
import java.util.UUID

/** Only the application owns the lease, journal, root pin and stage. Close after helper retirement. */
class WorkspaceMutationPin internal constructor(
    val root: WorkspaceRootPin, previous: StructStat?, val newOwnerUid: Int, private val stage: WorkspaceStageReservation?,
    private val resources: WorkspaceResources
) : Closeable {
    val targetDevice = previous?.st_dev ?: 0L
    val targetInode = previous?.st_ino ?: 0L
    val targetUid = previous?.st_uid ?: -1
    val stageName get() = stage?.name
    private var closed = false

    @Synchronized fun confirmStage(device: Long, inode: Long, uid: Int) {
        if (closed || stage == null) throw WorkspaceFailure("conflict")
        stage.confirm(device, inode, uid)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try { stage?.close() } finally { resources.close() }
    }
}

/** The helper cannot receive contents until both processes have pinned this new directory entry. */
internal class WorkspaceStageReservation(
    private val parent: WorkspaceFd, private val walk: DirectoryWalk, root: String, target: String,
    replacementUid: Int, journal: WorkspaceStageJournal, resources: WorkspaceResources
) : Closeable {
    val name = STAGE_PREFIX + UUID.randomUUID()
    private val record = parent.stat().let {
        WorkspaceStageJournal.Record(root, target, name, it.st_dev, it.st_ino, replacementUid = replacementUid)
    }
    private val ticket = resources.own(journal.prepare(record))
    private var confirmed: WorkspaceFd? = null

    fun confirm(device: Long, inode: Long, uid: Int) {
        if (confirmed != null || uid != 0 && uid != 2000) throw WorkspaceFailure("conflict")
        walk.verify(parent)
        val leaf = openLeaf(parent, name, read = false) ?: throw WorkspaceFailure("conflict")
        try {
            val stat = leaf.stat()
            if (stat.st_dev != device || stat.st_ino != inode || stat.st_uid != uid || stat.st_size != 0L ||
                stat.st_mode and 4095 != 384) throw WorkspaceFailure("conflict")
            ticket.write(record.copy(stageDev = device, stageIno = inode, stageUid = uid))
            confirmed = leaf
        } catch (failure: Throwable) {
            leaf.close()
            throw failure
        }
    }

    override fun close() {
        val stage = confirmed
        if (stage == null) {
            // Unconfirmed identity after a hard crash: preserve the record if a name exists.
            openLeaf(parent, name, read = false)?.use { return }
            fileCall { Os.fsync(parent.fd) }
        } else {
            stage.use { removeOwnedStage(parent, name, it) }
        }
        runCatching { ticket.clear() }
    }
}

/** The helper does not inherit Environment or a Context from the application. */
internal class WorkspaceMutationRoot private constructor(
    private val base: File, private val components: List<String>,
    private val trustedMountPrefix: Int, val dedicated: Boolean
) {
    fun walk(descendants: List<String>, check: () -> Unit, verify: (WorkspaceFd) -> Unit = {},
             create: (() -> Unit) -> Unit = { throw WorkspaceFailure("permission_denied") }) =
        DirectoryWalk(base, components, descendants, check, trustedMountPrefix, verify, create)

    fun pinnedWalk(path: String, device: Long, inode: Long, mount: Long, descendants: List<String>,
                   transferred: WorkspaceTransferredRoot?, check: () -> Unit, validate: (WorkspaceFd) -> Unit = {}): DirectoryWalk {
        val verify: (WorkspaceFd) -> Unit = { selected ->
            verifyPinnedRoot(selected, device, inode, mount)
            validate(selected)
        }
        return transferred?.walk(path, device, inode, mount, descendants, check, verify) ?: walk(descendants, check, verify)
    }

    companion object {
        fun parent(path: String, trusted: File?): WorkspaceMutationRoot {
            val parts = parts(path)
            dedicatedRoot(parts)?.let {
                if (trusted != File(it.base, "mcp-workspace")) throw WorkspaceFailure("permission_denied")
                return it
            }
            val shared = WorkspaceFiles.sharedRootComponents(path)
            val primary = Environment.getExternalStorageDirectory()
            if (primary.path != shared.take(3).joinToString("/", prefix = "/")) throw WorkspaceFailure("permission_denied")
            return WorkspaceMutationRoot(primary, shared.drop(3), 0, false)
        }

        fun helper(path: String): WorkspaceMutationRoot {
            val parts = parts(path)
            dedicatedRoot(parts)?.let { return it }
            return WorkspaceMutationRoot(File("/"), WorkspaceFiles.sharedRootComponents(path), 3, false)
        }

        private fun parts(path: String): List<String> {
            if (path.isEmpty() || !McpFsPath.isValidWorkDirectory(path)) throw WorkspaceFailure("permission_denied")
            val parts = path.substring(1).split('/')
            if (parts.size > 64 || parts.any { it.startsWith(STAGE_PREFIX, ignoreCase = true) }) {
                throw WorkspaceFailure("permission_denied")
            }
            return parts
        }

        private fun dedicatedRoot(parts: List<String>): WorkspaceMutationRoot? {
            if (parts.first() != "data") return null
            val pkg = when {
                parts.getOrNull(1) == "data" -> 2
                parts.getOrNull(1) == "user" && parts.getOrNull(2)?.let {
                    it.toIntOrNull()?.takeIf { id -> id >= 0 }?.toString() == it
                } == true -> 3
                else -> return null
            }
            if (parts.getOrNull(pkg) != BuildConfig.APPLICATION_ID || parts.getOrNull(pkg + 1) != "files" ||
                parts.getOrNull(pkg + 2) != "mcp-workspace") return null
            // This OS-managed prefix may include Android's /data/user/0 alias. All untrusted components
            // start with mcp-workspace and are opened relative to an fd with no-follow and mount checks.
            val files = File(parts.take(pkg + 2).joinToString("/", prefix = "/"))
            return WorkspaceMutationRoot(files, parts.drop(pkg + 2), 0, true)
        }
    }
}

internal fun verifyPinnedRoot(selected: WorkspaceFd, device: Long, inode: Long, mountId: Long) {
    val stat = selected.stat()
    if (stat.st_dev != device || stat.st_ino != inode || selected.mountId != mountId) {
        throw WorkspaceFailure("capability_unavailable")
    }
}

internal fun verifyPinnedLeaf(leaf: WorkspaceFd?, device: Long, inode: Long, uid: Int) {
    val stat = leaf?.stat()
    if ((stat?.st_dev ?: 0L) != device || (stat?.st_ino ?: 0L) != inode || (stat?.st_uid ?: -1) != uid) {
        throw WorkspaceFailure("conflict")
    }
}
