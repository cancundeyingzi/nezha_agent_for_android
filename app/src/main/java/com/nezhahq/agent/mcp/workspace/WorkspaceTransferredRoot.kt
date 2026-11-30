package com.nezhahq.agent.mcp.workspace

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.Closeable
import java.io.File

/** The directory received over the authenticated local socket carries the sender's kernel mount. */
class WorkspaceTransferredRoot private constructor(
    private val directory: WorkspaceFd, private val path: String, private val device: Long,
    private val inode: Long, private val mount: Long, private val named: WorkspaceMutationRoot
) : Closeable {
    private var closed = false

    internal fun walk(expectedPath: String, expectedDevice: Long, expectedInode: Long, expectedMount: Long,
                      descendants: List<String>, check: () -> Unit, verify: (WorkspaceFd) -> Unit): DirectoryWalk {
        if (expectedPath != path || expectedDevice != device || expectedInode != inode || expectedMount != mount) {
            throw WorkspaceFailure("permission_denied")
        }
        return DirectoryWalk(File(path), emptyList(), descendants, check, verifyRoot = verify,
            openBase = { duplicateAtCurrentName(check) })
    }

    @Synchronized private fun duplicateAtCurrentName(check: () -> Unit): WorkspaceFd {
        if (closed) throw WorkspaceFailure("permission_denied")
        verifyPinnedRoot(directory, device, inode, mount)
        // A second path walk checks that the selected local name still designates this directory.
        // All child opens and mutations use the received open file description, never this alias.
        named.walk(emptyList(), check).open(false).use {
            if (!it.stat().sameNode(directory.stat())) throw WorkspaceFailure("conflict")
        }
        return WorkspaceFd.take(directory.duplicate())
    }

    @Synchronized override fun close() {
        if (!closed) { closed = true; directory.close() }
    }

    companion object {
        /** Consumes descriptor on both success and rejection. */
        fun take(rootPath: String, device: Long, inode: Long, mountId: Long, descriptor: ParcelFileDescriptor,
                 check: () -> Unit): WorkspaceTransferredRoot {
            val directory = WorkspaceFd.take(descriptor)
            try {
                val named = WorkspaceMutationRoot.helper(rootPath)
                if (device < 0 || inode <= 0 || mountId <= 0 || !OsConstants.S_ISDIR(directory.stat().st_mode)) {
                    throw WorkspaceFailure("permission_denied")
                }
                val result = WorkspaceTransferredRoot(directory, rootPath, device, inode, mountId, named)
                result.duplicateAtCurrentName(check).close()
                return result
            } catch (failure: Throwable) {
                directory.close()
                throw failure
            }
        }
    }
}
