package com.nezhahq.agent.mcp.workspace

import com.nezhahq.agent.core.mcp.FsDeleteResult
import com.nezhahq.agent.core.mcp.FsWriteRequest
import com.nezhahq.agent.core.mcp.FsWriteResult
import com.nezhahq.agent.core.mcp.McpRequestRules
import com.nezhahq.agent.core.mcp.McpValidation
import com.nezhahq.agent.core.task.TaskTypes
import com.nezhahq.agent.mcp.McpParseResult
import com.nezhahq.agent.mcp.McpRequestParser
import com.nezhahq.agent.mcp.McpResultEncoder
import org.junit.Assert.*
import org.junit.Test

class WorkspaceMutationContractTest {
    private fun write(json: String) = (McpRequestParser.parse(TaskTypes.FS_WRITE, json) as McpParseResult.Parsed)
        .request as FsWriteRequest

    @Test fun missingContentAndInvalidMetadataAreBusinessErrorsButWrongTypesAreParseErrors() {
        val empty = write("""{"path":"/allowed/f","content":""}""")
        assertTrue(McpRequestRules.prepare(empty) is McpValidation.Valid)
        assertEquals(0, decodeWriteContent(empty).size)
        for (request in listOf(write("""{"path":"/allowed/f"}"""), empty.copy(mode = "4755"),
                empty.copy(ifMatchSha256 = "short"), empty.copy(encoding = "hex"))) {
            assertTrue(McpRequestRules.prepare(request) is McpValidation.Invalid)
        }
        for (json in listOf("""{"path":false}""", """{"content":null}""", """{"create_dirs":"true"}""",
                """{"content":"first","content":"second"}""")) {
            assertTrue(McpRequestParser.parse(TaskTypes.FS_WRITE, json) is McpParseResult.Invalid)
        }
        assertTrue(McpRequestParser.parse(TaskTypes.FS_DELETE, """{"recursive":1}""") is McpParseResult.Invalid)
    }

    @Test fun writeLimitsApplyToDecodedBytesForBothEncodings() {
        val limit = 512 * 1024
        val request = FsWriteRequest("/allowed/f", "é".repeat(limit / 2))
        assertEquals(limit, decodeWriteContent(request).size)
        assertThrows(WorkspaceFailure::class.java) { decodeWriteContent(request.copy(content = request.content + "a")) }
        for (count in listOf(limit, limit + 1)) {
            val encoded = java.util.Base64.getEncoder().encodeToString(ByteArray(count))
            val binary = request.copy(content = encoded, encoding = "base64")
            if (count == limit) assertEquals(limit, decodeWriteContent(binary).size)
            else assertThrows(WorkspaceFailure::class.java) { decodeWriteContent(binary) }
        }
        assertThrows(WorkspaceFailure::class.java) { decodeWriteContent(request.copy(content = "!", encoding = "base64")) }
    }

    @Test fun mutationResultsHaveOfficialFieldsAndReportPartialDeletion() {
        val encoder = McpResultEncoder()
        assertEquals("""{"size":1,"sha256":"abc"}""", encoder.encode(1, TaskTypes.FS_WRITE, FsWriteResult(1,"abc")).data)
        val partial = encoder.encode(2, TaskTypes.FS_DELETE, FsDeleteResult(3, "permission_denied"))
        assertTrue(partial.successful)
        assertEquals("""{"deleted_count":3,"error":"permission_denied"}""", partial.data)
    }
}
