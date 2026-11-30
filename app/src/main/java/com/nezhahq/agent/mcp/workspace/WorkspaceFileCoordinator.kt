package com.nezhahq.agent.mcp.workspace

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.nezhahq.agent.core.mcp.McpFsPath
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Locale

class WorkspaceFailure internal constructor(code: String, val deletedCount: Int = 0) : IOException(code)

internal const val STAGE_PREFIX = ".nezha-mcp-stage-"
internal const val MAX_WORKSPACE_BYTES = 100L * 1024 * 1024
internal data class WorkspaceNode(val device: Long, val inode: Long)
internal fun StructStat.node() = WorkspaceNode(st_dev, st_ino)
internal data class WorkspaceIdentity(val parent: WorkspaceNode, val name: String, val leaf: WorkspaceNode?,
                                      val ancestors: Set<WorkspaceNode>) {
    fun overlaps(other: WorkspaceIdentity) =
        (parent == other.parent && name.equals(other.name, ignoreCase = true)) ||
            (leaf != null && (leaf == other.leaf || leaf in other.ancestors)) ||
            (other.leaf != null && other.leaf in ancestors)
}

/** Only descendants are addressable. Internal staging names cannot be opened through these tools. */
internal fun relativeComponents(path: String, root: String): List<String> {
    if (!path.startsWith('/') || path.length > 4096 || '\u0000' in path) throw WorkspaceFailure("invalid_argument")
    val cleaned = McpFsPath.cleanAbsolute(path)
    if (root == "/" || !cleaned.startsWith("$root/")) throw WorkspaceFailure("permission_denied")
    val components = cleaned.removePrefix("$root/").split('/')
    if (components.size > 64 || components.any { it.startsWith(STAGE_PREFIX, ignoreCase = true) }) {
        throw WorkspaceFailure("permission_denied")
    }
    return components
}

/** Path leases span namespace changes and uploads. No monitor is held across file or network IO. */
object WorkspaceFileCoordinator {
    private val paths = mutableMapOf<String, WorkspaceIdentity?>()
    private val reservedBytes = mutableMapOf<Long, Long>()
    private const val MAX_LEASES = 8

    fun reserveLegacy(target: File): Closeable {
        val canonical = try { target.canonicalPath } catch (_: IOException) { throw WorkspaceFailure("io_error") }
        if (canonical.split('/').any { it.startsWith(STAGE_PREFIX, ignoreCase = true) }) throw WorkspaceFailure("permission_denied")
        val lease = acquire(canonical)
        try {
            if (Build.VERSION.SDK_INT != 0) {
                val resolved = File(canonical)
                val parent = resolved.parentFile ?: throw WorkspaceFailure("permission_denied")
                fileCall {
                    val leaf = try { Os.stat(canonical).node() } catch (failure: ErrnoException) {
                        if (failure.errno == OsConstants.ENOENT) null else throw failure
                    }
                    val ancestors = generateSequence(parent) { it.parentFile }.map { Os.stat(it.path).node() }.toSet()
                    lease.bind(WorkspaceIdentity(Os.stat(parent.path).node(), resolved.name, leaf, ancestors))
                }
            }
            return lease
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }

    /** A different UID can see a different mount namespace. Its short save excludes all namespace mutations. */
    fun reservePrivilegedLegacy(): Closeable = acquire("/")

    /** The ordinary Web uploader and its app cache reserve on the same st_dev key as MCP. */
    fun reserveLegacySpace(directory: File, size: Long): Closeable {
        if (Build.VERSION.SDK_INT == 0) {
            // Android platform calls are stubbed on the host. Reservation arithmetic has separate JVM tests.
            return reserveSpace(0L, size, Long.MAX_VALUE)
        }
        val device = Os.stat(directory.path).st_dev
        val disk = Os.statvfs(directory.path)
        return reserveSpace(device, size, availableBytes(disk.f_frsize, disk.f_bavail))
    }

    @Synchronized
    internal fun acquire(path: String): Lease {
        // Primary emulated storage can be case-insensitive; conservatively serialize both spellings.
        val key = path.lowercase(Locale.ROOT)
        if (paths.size >= MAX_LEASES || paths.keys.any {
                it == key || it.startsWith("$key/") || key.startsWith("$it/") || it == "/" || key == "/"
            }) throw WorkspaceFailure("busy")
        paths[key] = null
        return Lease(key)
    }

    internal class Lease(private val key: String) : Closeable {
        private var closed = false
        fun bind(identity: WorkspaceIdentity) = synchronized(WorkspaceFileCoordinator) {
            if (closed || paths.any { (otherKey, other) -> otherKey != key && other != null && identity.overlaps(other) }) {
                throw WorkspaceFailure("busy")
            }
            paths[key] = identity
        }
        override fun close() = synchronized(WorkspaceFileCoordinator) {
            if (!closed) {
                paths.remove(key)
                closed = true
            }
        }
    }

    @Synchronized
    internal fun reserveSpace(device: Long, size: Long, available: Long): Closeable {
        val reserved = reservedBytes[device] ?: 0L
        if (size !in 0..MAX_WORKSPACE_BYTES || size > available - reserved) throw WorkspaceFailure("insufficient_space")
        reservedBytes[device] = reserved + size
        return once { synchronized(this) {
            val remaining = (reservedBytes[device] ?: 0L) - size
            if (remaining == 0L) reservedBytes.remove(device) else reservedBytes[device] = remaining
        } }
    }

    private fun once(action: () -> Unit): Closeable = object : Closeable {
        private var closed = false
        @Synchronized override fun close() {
            if (!closed) { closed = true; action() }
        }
    }
}

internal fun availableBytes(blockSize: Long, blocks: Long): Long =
    if (blockSize > 0 && blocks in 0..Long.MAX_VALUE / blockSize) blockSize * blocks else 0L
