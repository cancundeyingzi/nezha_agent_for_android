package com.nezhahq.agent.mcp.transfer

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.nezhahq.agent.core.mcp.McpFsPath
import com.nezhahq.agent.core.mcp.McpLimits
import com.nezhahq.agent.mcp.McpRequestParser
import com.nezhahq.agent.mcp.utf8BytesUpTo
import java.io.StringReader

internal const val MAX_TRANSFER_BYTES = 100L * 1024 * 1024

internal data class TransferRequest(
    val upload: Boolean,
    val path: String,
    val size: Long,
    val mode: Int?,
    val createDirs: Boolean,
    val ifMatch: String?,
    val expected: String?
)

/** A valid unique stream id lets us report field errors on the official side channel. */
internal data class TransferIntake(val id: String, val request: TransferRequest?)

private val fieldTypes = mapOf(
    "stream_id" to JsonToken.STRING, "op" to JsonToken.STRING, "path" to JsonToken.STRING,
    "size" to JsonToken.NUMBER, "mode" to JsonToken.STRING, "create_dirs" to JsonToken.BOOLEAN,
    "if_match_sha256" to JsonToken.STRING, "expected_sha256" to JsonToken.STRING
)
private val octalMode = Regex("0?[0-7]{3}")
private val digest = Regex("[0-9a-f]{64}")
private val unsignedInteger = Regex("0|[1-9][0-9]*")

internal fun parseTransfer(data: String): TransferIntake? {
    if (utf8BytesUpTo(data, McpLimits.MAX_REQUEST_BYTES) > McpLimits.MAX_REQUEST_BYTES) return null
    return try {
        JsonReader(StringReader(McpRequestParser.checkedReaderInput(data))).use { reader ->
            reader.isLenient = false
            val seen = mutableSetOf<String>()
            val values = mutableMapOf<String, String>()
            var invalid = false
            reader.beginObject()
            while (reader.hasNext()) {
                val field = reader.nextName()
                val type = fieldTypes[field]
                if (type == null) {
                    McpRequestParser.skipUnknown(reader, 2)
                } else if (!seen.add(field) || reader.peek() != type) {
                    if (field == "stream_id") return null
                    invalid = true
                    McpRequestParser.skipUnknown(reader, 2)
                } else {
                    values[field] = if (type == JsonToken.BOOLEAN) reader.nextBoolean().toString() else reader.nextString()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) return null
            val id = values["stream_id"] ?: return null
            if (id.isBlank() || utf8BytesUpTo(id, 256) > 256 || id.any { it.isISOControl() } ||
                !Charsets.UTF_8.newEncoder().canEncode(id)) return null
            TransferIntake(id, if (invalid) null else prepareRequest(values))
        }
    } catch (_: Exception) {
        // Syntax errors (including Gson reader paths) must not disclose request data.
        null
    }
}

private fun prepareRequest(values: Map<String, String>): TransferRequest? {
    val upload = when (values["op"]) {
        "upload" -> true
        "download" -> false
        else -> return null
    }
    val raw = values["path"] ?: return null
    if (!raw.startsWith('/') || '\u0000' in raw || utf8BytesUpTo(raw, 4096) > 4096 ||
        !Charsets.UTF_8.newEncoder().canEncode(raw)) return null
    // Go encodes size with omitempty, including zero-length uploads.
    val size = values["size"]?.let {
        if (!unsignedInteger.matches(it)) return null
        it.toLongOrNull() ?: return null
    } ?: 0L
    if (size > MAX_TRANSFER_BYTES) return null
    val mode = values["mode"]?.let { if (octalMode.matches(it)) it.toInt(8) else return null }
    val ifMatch = values["if_match_sha256"]
    val expected = values["expected_sha256"]
    if (ifMatch != null && !digest.matches(ifMatch) || expected != null && !digest.matches(expected)) return null
    return TransferRequest(upload, McpFsPath.cleanAbsolute(raw), size, mode, values["create_dirs"] == "true", ifMatch, expected)
}
