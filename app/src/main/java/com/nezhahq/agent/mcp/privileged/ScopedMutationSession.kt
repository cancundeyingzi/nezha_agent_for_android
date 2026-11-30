package com.nezhahq.agent.mcp.privileged

import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Gate
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Open
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Operation
import com.nezhahq.agent.mcp.transport.HelperDeadline
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.transport.HelperProtocol.Reader
import com.nezhahq.agent.mcp.transport.HelperProtocol.Writer
import com.nezhahq.agent.mcp.transport.ProtocolFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import com.nezhahq.agent.mcp.workspace.WorkspaceTransferredRoot
import java.nio.ByteBuffer

/** One reader owns the control pipe through the terminal, including every unlink/rename permit. */
internal class ScopedMutationSession(private val reader: Reader, private val writer: Writer,
                                     private val lifetime: HelperDeadline) {
    private var applied = 0
    private var completed = false

    private fun checkTime() {
        if (lifetime.remainingMillis <= 0) throw WorkspaceFailure("timeout")
    }

    fun run() {
        val pin = ScopedMutationProtocol.decodePin(reader.payload(reader.header(setOf(Kind.MUT_PIN))))
        val transferred = try { ScopedRootReceiver.receive(pin, lifetime, ::checkTime) }
        catch (failure: WorkspaceFailure) {
            writer.frame(Kind.MUT_ERROR, ScopedMutationProtocol.encodeFailure(failure))
            return
        }
        transferred.use {
            writer.frame(Kind.MUT_PIN_OK, empty)
            controls(pin.binding, transferred)
        }
    }

    private fun controls(pinned: ScopedReadProtocol.Binding, transferred: WorkspaceTransferredRoot) {
        var recovered = 0
        while (true) {
            checkTime()
            val header = reader.header(if (recovered < 4) recoverOrOpen else onlyOpen)
            val bytes = reader.payload(header)
            if (header.kind == Kind.MUT_OPEN) {
                val open = ScopedMutationProtocol.decode(bytes)
                if (open.binding != pinned) throw ProtocolFailure()
                execute(open, transferred)
                return
            }
            val record = ScopedMutationProtocol.decodeRecovery(bytes)
            val root = record.binding
            checkRoot(pinned, root)
            try {
                WorkspaceFiles.recoverPinnedStage(root.root, root.device, root.inode, root.mount,
                    "${root.root}/${root.relative}", record.stageName, record.parentDevice, record.parentInode,
                    record.stageDevice, record.stageInode, record.stageUid, record.replacementUid, ::checkTime, transferred)
                writer.frame(Kind.MUT_RECOVERED, empty)
            } catch (failure: WorkspaceFailure) {
                writer.frame(Kind.MUT_RECOVER_FAILED, ScopedMutationProtocol.encodeFailure(failure))
            }
            recovered++
        }
    }

    private fun checkRoot(first: ScopedReadProtocol.Binding, current: ScopedReadProtocol.Binding) {
        if (first.root != current.root || first.device != current.device ||
            first.inode != current.inode || first.mount != current.mount) throw ProtocolFailure()
    }

    private fun execute(open: Open, transferred: WorkspaceTransferredRoot) {
        val result = try {
            val root = open.binding
            val path = "${root.root}/${root.relative}"
            checkTime()
            when (open.operation) {
                Operation.DELETE -> {
                    val count = WorkspaceFiles.deletePinned(root.root, root.device, root.inode, root.mount, path,
                        open.recursive, open.targetDevice, open.targetInode, open.targetUid, ::checkTime,
                        { gate(Gate.REMOVE, it) }, { gate(Gate.COMPLETE, it) }, transferred)
                    ByteBuffer.allocate(4).putInt(count).array()
                }
                Operation.WRITE, Operation.UPLOAD -> {
                    val stage = checkNotNull(open.stage)
                    val receipt = WorkspaceFiles.openPinnedUpload(root.root, root.device, root.inode, root.mount, path,
                        open.size, open.mode, open.ifMatch, stage.name,
                        open.targetDevice, open.targetInode, open.targetUid, open.newOwnerUid,
                        ::checkTime, ::registerStage, transferred).use { upload ->
                        writer.frame(Kind.MUT_READY, empty)
                        var received = 0L
                        var expected: String? = null
                        while (true) {
                            checkTime()
                            val header = reader.header(dataOrFinish)
                            val bytes = reader.payload(header)
                            if (header.kind == Kind.MUT_FINISH) {
                                expected = ScopedMutationProtocol.finish(bytes)
                                break
                            }
                            if (bytes.size > open.size - received) throw WorkspaceFailure("invalid_argument")
                            upload.write(bytes)
                            received += bytes.size
                        }
                        if (received != open.size) throw WorkspaceFailure("conflict")
                        upload.commit(expected) { action -> gate(Gate.COMPLETE, action) }
                    }
                    ScopedMutationProtocol.encodeReceipt(receipt)
                }
            }
        } catch (failure: WorkspaceFailure) {
            val count = if (open.operation == Operation.DELETE) maxOf(applied, failure.deletedCount) else 0
            val code = if (completed) "commit_unconfirmed" else failure.message ?: "io_error"
            writer.frame(Kind.MUT_ERROR, ScopedMutationProtocol.encodeFailure(WorkspaceFailure(code, count)))
            return
        }
        writer.frame(Kind.MUT_DONE, result)
    }

    internal fun gate(gate: Gate, action: () -> Unit) {
        checkTime()
        writer.frame(Kind.MUT_GATE, byteArrayOf(gate.tag.toByte()))
        reader.payload(reader.header(allow))
        checkTime()
        action()
        applied++
        if (gate == Gate.COMPLETE) completed = true
        writer.frame(Kind.MUT_APPLIED, empty)
    }

    private fun registerStage(device: Long, inode: Long, uid: Int) {
        checkTime()
        writer.frame(Kind.MUT_STAGE, ByteBuffer.allocate(20).putLong(device).putLong(inode).putInt(uid).array())
        reader.payload(reader.header(stageOk))
        checkTime()
    }

    private companion object {
        val empty = ByteArray(0)
        val allow = setOf(Kind.MUT_ALLOW)
        val stageOk = setOf(Kind.MUT_STAGE_OK)
        val onlyOpen = setOf(Kind.MUT_OPEN)
        val recoverOrOpen = setOf(Kind.MUT_OPEN, Kind.MUT_RECOVER)
        val dataOrFinish = setOf(Kind.MUT_DATA, Kind.MUT_FINISH)
    }
}
