package com.nezhahq.agent.mcp.privileged

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.nezhahq.agent.mcp.transport.HelperDeadline
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceMutationRoot
import com.nezhahq.agent.mcp.workspace.WorkspaceTransferredRoot
import com.nezhahq.agent.mcp.workspace.fileCall
import java.io.IOException
import java.security.MessageDigest

/** The parent announces a one-time rendezvous over the existing verified control pipe. */
internal object ScopedRootReceiver {
    fun receive(pin: ScopedMutationProtocol.Pin, deadline: HelperDeadline, check: () -> Unit): WorkspaceTransferredRoot {
        check()
        val root = pin.binding
        var received: ParcelFileDescriptor? = null
        try {
            LocalSocket().use { socket ->
                socket.connect(LocalSocketAddress(pin.socketName, LocalSocketAddress.Namespace.ABSTRACT))
                socket.soTimeout = deadline.remainingMillis.coerceIn(1, 5000).toInt()
                val peer = socket.peerCredentials ?: throw WorkspaceFailure("permission_denied")
                if (peer.uid != pin.parentUid || peer.pid != pin.parentPid) throw WorkspaceFailure("permission_denied")
                socket.outputStream.write(pin.clientProof)
                socket.outputStream.flush()
                socket.shutdownOutput()
                received = readDescriptor(socket, pin.serverProof)
            }
            check()
            val descriptor = checkNotNull(received)
            if (WorkspaceMutationRoot.helper(root.root).dedicated &&
                fileCall { Os.fstat(descriptor.fileDescriptor).st_uid } != pin.parentUid) {
                throw WorkspaceFailure("permission_denied")
            }
            // take owns the descriptor on both success and failure.
            received = null
            return WorkspaceTransferredRoot.take(root.root, root.device, root.inode, root.mount, descriptor, check)
        } catch (failure: WorkspaceFailure) {
            throw failure
        } catch (failure: IOException) {
            val cause = failure.cause as? ErrnoException
            val denied = cause?.errno == OsConstants.EACCES || cause?.errno == OsConstants.EPERM ||
                failure.message?.contains("Permission denied", ignoreCase = true) == true
            throw WorkspaceFailure(if (denied) "permission_denied" else "capability_unavailable")
        } catch (_: SecurityException) {
            throw WorkspaceFailure("permission_denied")
        } finally { received?.close() }
    }

    private fun readDescriptor(socket: LocalSocket, expected: ByteArray): ParcelFileDescriptor {
        val proof = ByteArray(expected.size)
        var offset = 0
        var owned: ParcelFileDescriptor? = null
        try {
            while (offset < proof.size) {
                val count = socket.inputStream.read(proof, offset, proof.size - offset)
                val rights = socket.ancillaryFileDescriptors.orEmpty()
                try {
                    if (count <= 0 || rights.size != (if (offset == 0) 1 else 0)) throw WorkspaceFailure("permission_denied")
                    if (offset == 0) owned = ParcelFileDescriptor.dup(rights.single())
                } finally {
                    for (fd in rights) runCatching { Os.close(fd) }
                }
                offset += count
            }
            val end = socket.inputStream.read()
            val extra = socket.ancillaryFileDescriptors.orEmpty()
            try {
                if (end != -1 || extra.isNotEmpty() || !MessageDigest.isEqual(expected, proof)) {
                    throw WorkspaceFailure("permission_denied")
                }
            } finally {
                for (fd in extra) runCatching { Os.close(fd) }
            }
            return checkNotNull(owned).also { owned = null }
        } finally { owned?.close() }
    }
}
