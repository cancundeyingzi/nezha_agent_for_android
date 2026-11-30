package com.nezhahq.agent.mcp.privileged

import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.transport.HelperProtocol
import com.nezhahq.agent.mcp.transport.ProtocolFailure
import com.nezhahq.agent.mcp.workspace.MAX_WORKSPACE_BYTES
import com.nezhahq.agent.mcp.workspace.STAGE_PREFIX
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceMutationRoot
import com.nezhahq.agent.mcp.workspace.WorkspaceReceipt
import com.nezhahq.agent.mcp.workspace.isWorkspaceStageName
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/** One parent-selected root, one target and one journaled staging name per operation. */
internal object ScopedMutationProtocol {
    enum class Operation(val tag: Int) { WRITE(1), UPLOAD(2), DELETE(3) }
    enum class Gate(val tag: Int) { REMOVE(1), COMPLETE(2) }
    data class Stage(val name: String)
    data class CreatedStage(val device: Long, val inode: Long, val uid: Int)
    data class Recovery(val binding: ScopedReadProtocol.Binding, val stageName: String,
                        val parentDevice: Long, val parentInode: Long, val stageDevice: Long,
                        val stageInode: Long, val stageUid: Int, val replacementUid: Int)
    class Pin(val binding: ScopedReadProtocol.Binding, val endpoint: ByteArray, val clientProof: ByteArray,
              val serverProof: ByteArray, val parentPid: Int, val parentUid: Int) {
        val socketName get() = "nz-ws-" + HelperProtocol.nonceArgument(endpoint)
    }
    data class Open(val binding: ScopedReadProtocol.Binding, val operation: Operation, val size: Long = 0,
                    val mode: Int? = null, val ifMatch: String? = null, val recursive: Boolean = false,
                    val stage: Stage? = null, val targetDevice: Long = 0, val targetInode: Long = 0,
                    val targetUid: Int = -1, val newOwnerUid: Int = -1)

    private val stageNameBytes = STAGE_PREFIX.length + 36
    private val digest = Regex("[0-9a-f]{64}")
    private val errors = listOf("io_error", "permission_denied", "not_found", "capability_unavailable", "conflict",
        "file_too_large", "timeout", "delete_limit", "commit_unconfirmed", "insufficient_space", "busy",
        "staging_unavailable", "invalid_argument")

    fun encode(open: Open): ByteArray {
        validate(open)
        val binding = ScopedReadProtocol.encode(open.binding)
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeByte(open.operation.tag)
                out.writeShort(binding.size)
                out.write(binding)
                out.writeLong(open.targetDevice)
                out.writeLong(open.targetInode)
                out.writeInt(open.targetUid)
                out.writeInt(open.newOwnerUid)
                if (open.operation == Operation.DELETE) {
                    out.writeBoolean(open.recursive)
                } else {
                    val stage = checkNotNull(open.stage)
                    out.writeLong(open.size)
                    out.writeShort(open.mode ?: -1)
                    out.writeBytes(stage.name)
                    open.ifMatch?.let(out::writeBytes)
                }
            }
        }.toByteArray()
    }

    fun decode(bytes: ByteArray): Open {
        if (bytes.size !in Kind.MUT_OPEN.minimum..Kind.MUT_OPEN.maximum) throw ProtocolFailure()
        val input = DataInputStream(ByteArrayInputStream(bytes))
        try {
            val tag = input.readUnsignedByte()
            val operation = Operation.entries.firstOrNull { it.tag == tag } ?: throw ProtocolFailure()
            val length = input.readUnsignedShort()
            if (length !in Kind.READ_OPEN.minimum..Kind.READ_OPEN.maximum || length > input.available()) {
                throw ProtocolFailure()
            }
            val binding = ScopedReadProtocol.decode(ByteArray(length).also(input::readFully))
            val targetDevice = input.readLong()
            val targetInode = input.readLong()
            val targetUid = input.readInt()
            val newOwnerUid = input.readInt()
            val open = if (operation == Operation.DELETE) {
                val recursive = input.readUnsignedByte()
                if (recursive !in 0..1 || input.available() != 0) throw ProtocolFailure()
                Open(binding, operation, recursive = recursive == 1, targetDevice = targetDevice,
                    targetInode = targetInode, targetUid = targetUid, newOwnerUid = newOwnerUid)
            } else {
                val size = input.readLong()
                val mode = input.readShort().toInt().takeUnless { it == -1 }
                val name = ByteArray(stageNameBytes).also(input::readFully).toString(Charsets.US_ASCII)
                if (input.available() != 0 && input.available() != 64) throw ProtocolFailure()
                val expected = finish(ByteArray(input.available()).also(input::readFully))
                Open(binding, operation, size, mode, expected, stage = Stage(name),
                    targetDevice = targetDevice, targetInode = targetInode, targetUid = targetUid, newOwnerUid = newOwnerUid)
            }
            validate(open)
            return open
        } catch (_: IOException) {
            throw ProtocolFailure()
        }
    }

    private fun validate(open: Open) {
        val root = validateRoot(open.binding)
        val absent = open.targetDevice == 0L && open.targetInode == 0L && open.targetUid == -1
        if (!absent && (open.targetDevice != open.binding.device || open.targetInode <= 0 || open.targetUid < 0)) {
            throw ProtocolFailure()
        }
        if (absent && root.dedicated && open.operation != Operation.DELETE) {
            if (open.newOwnerUid < 0) throw ProtocolFailure()
        } else if (open.newOwnerUid != -1) throw ProtocolFailure()
        if (open.operation == Operation.DELETE) {
            if (absent || open.stage != null || open.size != 0L || open.mode != null || open.ifMatch != null) {
                throw ProtocolFailure()
            }
            return
        }
        val stage = open.stage ?: throw ProtocolFailure()
        val limit = if (open.operation == Operation.WRITE) 512 * 1024L else MAX_WORKSPACE_BYTES
        if (open.recursive || open.size !in 0..limit || open.mode != null && open.mode !in 0..511 ||
            open.ifMatch != null && !digest.matches(open.ifMatch) || !isWorkspaceStageName(stage.name)) throw ProtocolFailure()
    }

    private fun validateRoot(binding: ScopedReadProtocol.Binding): WorkspaceMutationRoot =
        try { WorkspaceMutationRoot.helper(binding.root) } catch (_: WorkspaceFailure) { throw ProtocolFailure() }

    private fun validateRecovery(record: Recovery) {
        validateRoot(record.binding)
        if (!isWorkspaceStageName(record.stageName) || record.parentDevice != record.binding.device ||
            record.stageDevice != record.binding.device || record.parentInode <= 0 || record.stageInode <= 0 ||
            record.stageInode == record.parentInode || record.stageUid !in setOf(0, 2000) || record.replacementUid < -1) {
            throw ProtocolFailure()
        }
    }

    fun encodeRecovery(record: Recovery): ByteArray {
        validateRecovery(record)
        val binding = ScopedReadProtocol.encode(record.binding)
        return ByteBuffer.allocate(2 + binding.size + stageNameBytes + 40)
            .putShort(binding.size.toShort()).put(binding).put(record.stageName.toByteArray(Charsets.US_ASCII))
            .putLong(record.parentDevice).putLong(record.parentInode).putLong(record.stageDevice)
            .putLong(record.stageInode).putInt(record.stageUid).putInt(record.replacementUid).array()
    }

    fun encodePin(pin: Pin): ByteArray {
        validatePin(pin)
        val binding = ScopedReadProtocol.encode(pin.binding)
        return ByteBuffer.allocate(104 + binding.size).putInt(pin.parentPid).putInt(pin.parentUid)
            .put(pin.endpoint).put(pin.clientProof).put(pin.serverProof).put(binding).array()
    }

    fun decodePin(bytes: ByteArray): Pin {
        if (bytes.size !in Kind.MUT_PIN.minimum..Kind.MUT_PIN.maximum) throw ProtocolFailure()
        val input = ByteBuffer.wrap(bytes)
        val pid = input.int
        val uid = input.int
        fun token() = ByteArray(HelperProtocol.NONCE_BYTES).also { input.get(it) }
        val endpoint = token()
        val client = token()
        val server = token()
        return Pin(ScopedReadProtocol.decode(ByteArray(input.remaining()).also { input.get(it) }),
            endpoint, client, server, pid, uid).also(::validatePin)
    }

    private fun validatePin(pin: Pin) {
        val root = validateRoot(pin.binding)
        if (pin.parentPid <= 1 || pin.parentUid < 10000 || pin.endpoint.size != HelperProtocol.NONCE_BYTES ||
            pin.clientProof.size != HelperProtocol.NONCE_BYTES || pin.serverProof.size != HelperProtocol.NONCE_BYTES ||
            pin.endpoint.contentEquals(pin.clientProof) || pin.endpoint.contentEquals(pin.serverProof) ||
            pin.clientProof.contentEquals(pin.serverProof)) throw ProtocolFailure()
        if (!root.dedicated && pin.binding.root.split('/')[3] != (pin.parentUid / 100000).toString()) throw ProtocolFailure()
    }

    fun decodeRecovery(bytes: ByteArray): Recovery {
        if (bytes.size !in 2..Kind.MUT_RECOVER.maximum) throw ProtocolFailure()
        val input = ByteBuffer.wrap(bytes)
        val size = input.short.toInt()
        if (size !in Kind.READ_OPEN.minimum..Kind.READ_OPEN.maximum || input.remaining() != size + stageNameBytes + 40) {
            throw ProtocolFailure()
        }
        val binding = ScopedReadProtocol.decode(ByteArray(size).also { input.get(it) })
        val name = ByteArray(stageNameBytes).also { input.get(it) }.toString(Charsets.US_ASCII)
        return Recovery(binding, name, input.long, input.long, input.long, input.long, input.int, input.int)
            .also(::validateRecovery)
    }

    fun stageCreated(bytes: ByteArray): CreatedStage {
        if (bytes.size != Kind.MUT_STAGE.maximum) throw ProtocolFailure()
        val input = ByteBuffer.wrap(bytes)
        return CreatedStage(input.long, input.long, input.int).also {
            if (it.device < 0 || it.inode <= 0 || it.uid < 0) throw ProtocolFailure()
        }
    }

    fun gate(bytes: ByteArray): Gate =
        Gate.entries.firstOrNull { it.tag.toByte() == bytes.singleOrNull() } ?: throw ProtocolFailure()

    fun finish(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val value = bytes.toString(Charsets.US_ASCII)
        if (!digest.matches(value)) throw ProtocolFailure()
        return value
    }

    fun receipt(bytes: ByteArray): WorkspaceReceipt {
        if (bytes.size != 72) throw ProtocolFailure()
        val size = ByteBuffer.wrap(bytes).long
        if (size !in 0..MAX_WORKSPACE_BYTES) throw ProtocolFailure()
        return WorkspaceReceipt(size, finish(bytes.copyOfRange(8, bytes.size)) ?: throw ProtocolFailure())
    }

    fun encodeReceipt(receipt: WorkspaceReceipt): ByteArray {
        if (receipt.size !in 0..MAX_WORKSPACE_BYTES || !digest.matches(receipt.sha256)) throw ProtocolFailure()
        return ByteBuffer.allocate(72).putLong(receipt.size).put(receipt.sha256.toByteArray(Charsets.US_ASCII)).array()
    }

    fun deleted(bytes: ByteArray): Int {
        if (bytes.size != 4) throw ProtocolFailure()
        return ByteBuffer.wrap(bytes).int.takeIf { it in 1..1000 } ?: throw ProtocolFailure()
    }

    fun encodeFailure(failure: WorkspaceFailure): ByteArray {
        if (failure.deletedCount !in 0..1000) throw ProtocolFailure()
        return ByteBuffer.allocate(5).put(errors.indexOf(failure.message).coerceAtLeast(0).toByte())
            .putInt(failure.deletedCount).array()
    }

    fun failure(bytes: ByteArray): WorkspaceFailure {
        if (bytes.size != 5) throw ProtocolFailure()
        val buffer = ByteBuffer.wrap(bytes)
        val code = errors.getOrNull(buffer.get().toInt()) ?: throw ProtocolFailure()
        val count = buffer.int
        if (count !in 0..1000) throw ProtocolFailure()
        return WorkspaceFailure(code, count)
    }
}
