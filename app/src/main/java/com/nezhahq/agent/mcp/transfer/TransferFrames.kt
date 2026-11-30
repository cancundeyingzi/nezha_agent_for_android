package com.nezhahq.agent.mcp.transfer

import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.workspace.WorkspaceReceipt
import java.nio.ByteBuffer

internal object TransferFrames {
    const val MAX_FRAME = 1024 * 1024
    const val CHUNK_BYTES = 64 * 1024
    private val magic = ByteString.copyFrom(byteArrayOf(-1, 5, -1, 5))
    private val emptyHash = ByteString.copyFrom(ByteArray(32))

    fun hello(id: String): ByteString = magic.concat(ByteString.copyFromUtf8(id))
    fun upload(size: Long): ByteString = header("NZTU", size)
    fun download(size: Long): ByteString = header("NZTD", size).concat(emptyHash)
    fun chunk(bytes: ByteArray, count: Int): ByteString =
        header("NZTC", count.toLong()).concat(ByteString.copyFrom(bytes, 0, count))

    fun success(size: Long, hash: ByteArray): ByteString {
        require(hash.size == 32)
        return header("NZTO", size).concat(ByteString.copyFrom(hash))
    }

    fun success(receipt: WorkspaceReceipt): ByteString {
        require(receipt.sha256.length == 64)
        val digest = ByteArray(32) { receipt.sha256.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return success(receipt.size, digest)
    }

    fun error(category: String): ByteString = ByteString.copyFromUtf8("NZTE" + category.take(128))

    private fun header(kind: String, size: Long): ByteString =
        ByteString.copyFrom(ByteBuffer.allocate(12).put(kind.toByteArray(Charsets.US_ASCII)).putLong(size).array())
}
