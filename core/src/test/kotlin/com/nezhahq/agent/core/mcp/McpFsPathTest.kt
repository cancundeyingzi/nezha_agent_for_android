package com.nezhahq.agent.core.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpFsPathTest {
    @Test fun localWorkDirectoryGrantsCannotBeSilentlyWidenedByCleaning() {
        assertTrue(McpFsPath.isValidWorkDirectory(""))
        assertTrue(McpFsPath.isValidWorkDirectory("/storage/emulated/0/Download/设备 文件"))
        val invalid = listOf("/", "relative", "/a/..", "/a/../b", "/a//b", "/a/", "/a/./b",
            "/a\u0000b", "/a\nb", "/\uD800", "/" + "目".repeat(1365))
        for (path in invalid) {
            assertFalse(McpFsPath.isValidWorkDirectory(path))
        }
    }

    @Test fun cleanMatchesLinuxLexicalRulesAndRemovesFinalSlashBeforeNoFollowOpen() {
        mapOf(
            "/" to "/", "////" to "/", "/.." to "/", "/../../a" to "/a",
            "/a//b///" to "/a/b", "/a/./b/." to "/a/b", "/a/b/../c" to "/a/c",
            "/linkdir/" to "/linkdir", "/linkdir/." to "/linkdir", "/linkdir/../file" to "/file",
            "/ 空格 /换\n行/中文/" to "/ 空格 /换\n行/中文", "/a\\b/.. /..." to "/a\\b/.. /..."
        ).forEach { (raw, clean) ->
            assertEquals(clean, McpFsPath.cleanAbsolute(raw))
            val list = (McpRequestRules.prepare(FsListRequest(raw)) as McpValidation.Valid).request as FsListRequest
            val read = (McpRequestRules.prepare(FsReadRequest(raw)) as McpValidation.Valid).request as FsReadRequest
            assertEquals(clean, list.path)
            assertEquals(clean, read.path)
        }
    }
}
