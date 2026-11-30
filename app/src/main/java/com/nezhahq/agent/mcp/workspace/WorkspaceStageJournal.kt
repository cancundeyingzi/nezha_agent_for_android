package com.nezhahq.agent.mcp.workspace

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/** Four durable ownership records. Only the application-process workspace backend opens them. */
internal class WorkspaceStageJournal(private val privateWorkspace: File, private val recover: (Record) -> Unit) {
    data class Record(
        val root: String, val target: String, val name: String, val parentDev: Long, val parentIno: Long,
        val stageDev: Long = 0, val stageIno: Long = 0, val replacementUid: Int = -1, val stageUid: Int = -1
    )

    private fun directory(): WorkspaceFd = fileCall {
        WorkspaceFd.open(privateWorkspace.parentFile!!.path, OsConstants.O_RDONLY, directory = true).use { trusted ->
            val path = "${trusted.anchor}/${STAGE_PREFIX}registry"
            if (mkdirIfMissing(path)) Os.fsync(trusted.fd)
            val dir = WorkspaceFd.open(path, OsConstants.O_RDONLY, directory = true)
            try {
                dir.requireSameMount(trusted)
                val stat = dir.stat()
                if (stat.st_uid != Os.getuid() || stat.st_mode and 63 != 0) throw WorkspaceFailure("permission_denied")
                dir
            } catch (failure: Throwable) {
                dir.close()
                throw failure
            }
        }
    }

    fun recoverStale() {
        directory().use { dir ->
            var unresolved: WorkspaceFailure? = null
            for (slot in 0 until SLOTS) {
                val ticket = ticket(dir, slot) ?: continue
                try { ticket.use { it.recover() } }
                catch (failure: WorkspaceFailure) { unresolved = failure }
            }
            unresolved?.let { throw it }
        }
    }

    fun prepare(record: Record): Ticket {
        val dir = directory()
        try {
            for (slot in 0 until SLOTS) {
                val ticket = ticket(dir, slot) ?: continue
                try {
                    ticket.recover()
                    ticket.write(record)
                    ticket.ownsDirectory = true
                    return ticket
                } catch (failure: Throwable) {
                    ticket.close()
                    if (failure !is WorkspaceFailure) throw failure
                }
            }
            throw WorkspaceFailure("staging_unavailable")
        } catch (failure: Throwable) {
            dir.close()
            throw failure
        }
    }

    private fun ticket(dir: WorkspaceFd, slot: Int): Ticket? {
        val key = privateWorkspace.parentFile!!.absolutePath to slot
        synchronized(active) { if (!active.add(key)) return null }
        return Ticket(dir, slot, key)
    }

    inner class Ticket(private val dir: WorkspaceFd, private val slot: Int, private val key: Pair<String, Int>) : Closeable {
        private val path = "${dir.anchor}/$slot.state"
        internal var ownsDirectory = false

        fun recover() {
            val state = openLeaf(dir, "$slot.state") ?: return
            val record = state.use { fd ->
                val size = fd.stat().st_size
                if (size !in 1..32_768L) throw WorkspaceFailure("staging_unavailable")
                val bytes = ByteArray(size.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    val n = fileCall { Os.pread(fd.fd, bytes, offset, bytes.size - offset, offset.toLong()) }
                    if (n <= 0) throw WorkspaceFailure("staging_unavailable")
                    offset += n
                }
                fileCall { DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val version = input.readInt()
                    if (version !in 1..2) throw WorkspaceFailure("staging_unavailable")
                    Record(input.readUTF(), input.readUTF(), input.readUTF(), input.readLong(), input.readLong(),
                        input.readLong(), input.readLong(), if (version == 2) input.readInt() else -1,
                        if (version == 2) input.readInt() else -1).also {
                        if (input.read() != -1 || it.replacementUid < -1 || it.stageUid !in setOf(-1, 0, 2000) ||
                            it.parentIno <= 0 || it.parentDev < 0 || it.stageIno < 0 || it.stageDev < 0 ||
                            (it.stageIno == 0L && (it.stageDev != 0L || it.stageUid != -1)) ||
                            !isWorkspaceStageName(it.name)) {
                            throw WorkspaceFailure("staging_unavailable")
                        }
                    }
                } }
            }
            recover(record)
            clear()
        }

        /** Same-directory rename preserves the previous complete record across a crash. */
        fun write(record: Record) = fileCall {
            val bytes = ByteArrayOutputStream().also { sink -> DataOutputStream(sink).use {
                it.writeInt(2)
                it.writeUTF(record.root)
                it.writeUTF(record.target)
                it.writeUTF(record.name)
                it.writeLong(record.parentDev)
                it.writeLong(record.parentIno)
                it.writeLong(record.stageDev)
                it.writeLong(record.stageIno)
                it.writeInt(record.replacementUid)
                it.writeInt(record.stageUid)
            } }.toByteArray()
            val pending = "${dir.anchor}/$slot.new"
            WorkspaceFd.open(pending, OsConstants.O_CREAT or OsConstants.O_WRONLY, mode = 384).use { fd ->
                val stat = fd.stat()
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_uid != Os.getuid()) {
                    throw WorkspaceFailure("staging_unavailable")
                }
                Os.ftruncate(fd.fd, 0)
                var offset = 0
                while (offset < bytes.size) {
                    val n = Os.write(fd.fd, bytes, offset, bytes.size - offset)
                    if (n <= 0) throw WorkspaceFailure("staging_unavailable")
                    offset += n
                }
                Os.fsync(fd.fd)
                requireNamed(pending, fd)
                Os.rename(pending, path)
                Os.fsync(dir.fd)
            }
        }

        fun clear() = fileCall {
            try { Os.remove(path) } catch (failure: ErrnoException) {
                if (failure.errno != OsConstants.ENOENT) throw failure
            }
            Os.fsync(dir.fd)
        }

        override fun close() {
            synchronized(active) { active.remove(key) }
            if (ownsDirectory) dir.close()
        }
    }

    private companion object {
        const val SLOTS = 4
        val active = mutableSetOf<Pair<String, Int>>()
    }
}

internal fun isWorkspaceStageName(name: String): Boolean {
    if (name.length != STAGE_PREFIX.length + 36 || !name.startsWith(STAGE_PREFIX)) return false
    return runCatching { STAGE_PREFIX + UUID.fromString(name.removePrefix(STAGE_PREFIX)).toString() == name }
        .getOrDefault(false)
}
