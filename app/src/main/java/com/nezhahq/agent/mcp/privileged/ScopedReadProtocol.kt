package com.nezhahq.agent.mcp.privileged

import com.nezhahq.agent.core.mcp.McpFsPath
import com.nezhahq.agent.mcp.transport.HelperDeadline
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.transport.HelperProtocol.Writer
import com.nezhahq.agent.mcp.transport.ProtocolFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import com.nezhahq.agent.mcp.workspace.relativeComponents
import java.nio.ByteBuffer

/** Only a read-only directory identity and one relative file name cross this boundary. */
internal object ScopedReadProtocol {
    data class Binding(val root: String, val relative: String, val device: Long, val inode: Long, val mount: Long)

    fun encode(binding: Binding): ByteArray {
        validate(binding)
        val root = binding.root.toByteArray(Charsets.UTF_8)
        val name = binding.relative.toByteArray(Charsets.UTF_8)
        if (root.size !in 1..4095 || name.size !in 1..4095 || name.toString(Charsets.UTF_8) != binding.relative) {
            throw ProtocolFailure()
        }
        return ByteBuffer.allocate(28 + root.size + name.size).putLong(binding.device).putLong(binding.inode)
            .putLong(binding.mount).putShort(root.size.toShort()).put(root).putShort(name.size.toShort()).put(name).array()
    }

    fun decode(bytes: ByteArray): Binding {
        if (bytes.size !in Kind.READ_OPEN.minimum..Kind.READ_OPEN.maximum) throw ProtocolFailure()
        val buffer = ByteBuffer.wrap(bytes)
        val dev = buffer.long
        val ino = buffer.long
        val mount = buffer.long
        fun text(): String {
            if (buffer.remaining() < 2) throw ProtocolFailure()
            val length = buffer.short.toInt()
            if (length !in 1..4095 || length > buffer.remaining()) throw ProtocolFailure()
            val value = ByteArray(length).also { buffer.get(it) }
            return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value)).toString()
        }
        val binding = Binding(text(), text(), dev, ino, mount)
        if (buffer.hasRemaining()) throw ProtocolFailure()
        validate(binding)
        return binding
    }

    private fun validate(binding: Binding) {
        if (!McpFsPath.isValidWorkDirectory(binding.root) || binding.root.isEmpty() ||
            binding.inode <= 0 || binding.mount <= 0 || binding.device < 0) throw ProtocolFailure()
        val fullPath = "${binding.root}/${binding.relative}"
        if (relativeComponents(fullPath, binding.root).joinToString("/") != binding.relative) throw ProtocolFailure()
    }

    private val errors = listOf("io_error", "permission_denied", "not_found", "capability_unavailable",
        "conflict", "file_too_large", "timeout")
    fun error(code: Byte): String = errors.getOrNull(code.toInt()) ?: "io_error"

    fun serve(binding: Binding, output: Writer, deadline: HelperDeadline) {
        val check = { if (deadline.remainingMillis <= 0) throw WorkspaceFailure("timeout") }
        try {
            WorkspaceFiles.openPinnedDownload(binding.root, binding.device, binding.inode, binding.mount,
                "${binding.root}/${binding.relative}", check).use { source ->
                output.frame(Kind.READ_SIZE, ByteBuffer.allocate(8).putLong(source.size).array())
                val buffer = ByteArray(Kind.READ_DATA.maximum)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    output.frame(Kind.READ_DATA, if (count == buffer.size) buffer else buffer.copyOf(count))
                }
            }
            output.frame(Kind.READ_END, ByteArray(0))
        } catch (failure: WorkspaceFailure) {
            output.frame(Kind.READ_ERROR, byteArrayOf(errors.indexOf(failure.message).coerceAtLeast(0).toByte()))
        }
    }
}
