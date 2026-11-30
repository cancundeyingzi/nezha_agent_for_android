package com.nezhahq.agent.core.mcp

/** Linux filepath.Clean semantics, without touching the filesystem or following a symlink. */
object McpFsPath {
    /** A local grant is either explicitly cleared or names one unambiguous absolute directory. */
    fun isValidWorkDirectory(path: String): Boolean {
        if (path.isEmpty()) return true
        if (path.length > 4095 || !path.startsWith('/') || path == "/" || path.any { it.isISOControl() }) return false
        val utf8 = path.toByteArray(Charsets.UTF_8)
        return utf8.size <= 4095 && utf8.toString(Charsets.UTF_8) == path && cleanAbsolute(path) == path
    }

    fun cleanAbsolute(path: String): String {
        require(path.startsWith('/') && '\u0000' !in path)
        val segments = ArrayList<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments.add(segment)
            }
        }
        return if (segments.isEmpty()) "/" else segments.joinToString("/", prefix = "/")
    }
}
