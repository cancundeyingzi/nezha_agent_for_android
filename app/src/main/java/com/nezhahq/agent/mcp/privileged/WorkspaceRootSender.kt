package com.nezhahq.agent.mcp.privileged

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.nezhahq.agent.mcp.transport.HelperProtocol
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceRootPin
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** The listening socket and verified duplicate each have one synchronous owner. No descriptor
 * travels through the control pipe or a filesystem path. */
internal object WorkspaceRootSender {
    private const val TIMEOUT_MS = 3_000

    fun send(root: WorkspaceRootPin, binding: ScopedReadProtocol.Binding, helper: HelperProtocol.Hello,
             announce: (ScopedMutationProtocol.Pin) -> Unit, authorize: () -> Unit, live: () -> Unit) {
        val pin = ScopedMutationProtocol.Pin(binding, HelperProtocol.nonce(), HelperProtocol.nonce(),
            HelperProtocol.nonce(), Process.myPid(), Process.myUid())
        try {
            LocalSocket().use { listener ->
                listener.bind(LocalSocketAddress(pin.socketName, LocalSocketAddress.Namespace.ABSTRACT))
                // SO_RCVTIMEO also bounds accept if readiness disappears between poll and accept.
                listener.soTimeout = TIMEOUT_MS
                val server = LocalServerSocket(listener.fileDescriptor) // borrows listener's FD
                authorize()
                announce(pin)
                val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS.toLong())
                val poll = StructPollfd().apply { fd = listener.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                val entries = arrayOf(poll)
                while (true) {
                    authorize()
                    val ready = Os.poll(entries, minOf(remaining(until), 100))
                    if (ready != 0) {
                        if (poll.revents.toInt() and OsConstants.POLLIN == 0) throw denied()
                        break
                    }
                }
                server.accept().use { peer ->
                    val credentials = peer.peerCredentials ?: throw denied()
                    authenticatePeer(helper, credentials.pid, credentials.uid, pin.clientProof) {
                        readProof(peer, until, authorize)
                    }
                    authorize()
                    root.duplicateDescriptor().use { copy ->
                        live()
                        peer.soTimeout = remaining(until)
                        peer.setFileDescriptorsForSend(arrayOf(copy.fileDescriptor))
                        peer.outputStream.write(pin.serverProof)
                    }
                    peer.shutdownOutput()
                }
            }
        } catch (failure: WorkspaceFailure) {
            throw failure
        } catch (_: IOException) {
            throw denied()
        } catch (_: ErrnoException) {
            throw denied()
        }
    }

    internal fun authenticatePeer(helper: HelperProtocol.Hello, pid: Int, uid: Int,
                                  expected: ByteArray, readProof: () -> ByteArray) {
        if (pid != helper.pid || uid != helper.uid) throw denied()
        if (!MessageDigest.isEqual(expected, readProof())) throw denied()
    }

    private fun readProof(peer: LocalSocket, until: Long, authorize: () -> Unit): ByteArray {
        val proof = ByteArray(HelperProtocol.NONCE_BYTES)
        var position = 0
        while (position < proof.size) {
            authorize()
            peer.soTimeout = remaining(until)
            val read = Os.read(peer.fileDescriptor, proof, position, proof.size - position)
            if (read <= 0) throw denied()
            position += read
        }
        peer.soTimeout = remaining(until)
        if (Os.read(peer.fileDescriptor, ByteArray(1), 0, 1) != 0) throw denied()
        return proof
    }

    private fun remaining(until: Long): Int {
        val nanos = until - System.nanoTime()
        if (nanos <= 0) throw denied()
        return TimeUnit.NANOSECONDS.toMillis(nanos).coerceAtLeast(1).toInt()
    }

    private fun denied() = WorkspaceFailure("capability_unavailable")
}
