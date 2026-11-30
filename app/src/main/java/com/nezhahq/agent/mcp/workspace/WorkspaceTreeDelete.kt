package com.nezhahq.agent.mcp.workspace

import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.Paths

/** Preflight the entire tree before its first unlink. No descriptor table proportional to tree size. */
@RequiresApi(26)
internal class WorkspaceTreeDelete(
    private val parentWalk: DirectoryWalk,
    private val parent: WorkspaceFd,
    private val root: WorkspaceFd,
    rootName: String,
    private val check: () -> Unit
) {
    private data class Entry(val name: String, val inode: WorkspaceNode, val directory: Boolean, val parent: Entry?)
    private val rootEntry = Entry(rootName, root.stat().node(), true, null)
    private val ordered = ArrayList<Entry>()
    private var inspected = 1

    fun execute(claim: (() -> Unit) -> Unit, complete: (() -> Unit) -> Unit): Int {
        walk(rootEntry, root, 0)
        var deleted = 0
        try {
            for (entry in ordered) {
                check()
                parentWalk.verify(parent)
                val chain = generateSequence(entry.parent) { it.parent }.toList().asReversed()
                WorkspaceResources().use { descriptors ->
                    var directory = parent
                    val names = ArrayList<Pair<String, WorkspaceFd>>(chain.size + 1)
                    for (ancestor in chain) {
                        val path = "${directory.anchor}/${ancestor.name}"
                        val child = if (ancestor === rootEntry) root else
                            descriptors.own(openExisting(directory, ancestor, read = true))
                        names.add(path to child)
                        directory = child
                    }
                    val leaf = descriptors.own(openExisting(directory, entry, read = false))
                    val leafPath = "${directory.anchor}/${entry.name}"
                    names.add(leafPath to leaf)
                    val gate = if (entry === rootEntry) complete else claim
                    val before = deleted
                    gate {
                        parentWalk.verify(parent)
                        for ((path, file) in names) requireNamed(path, file)
                        fileCall { Os.remove(leafPath) }
                        deleted++
                    }
                    if (deleted == before) throw WorkspaceFailure("permission_denied")
                    syncCommitted(directory, deleted)
                }
            }
        } catch (failure: WorkspaceFailure) {
            throw WorkspaceFailure(failure.message ?: "io_error", deleted)
        }
        return deleted
    }

    private fun walk(entry: Entry, fd: WorkspaceFd, depth: Int) {
        check()
        if (entry.directory) {
            fileCall {
                Files.newDirectoryStream(Paths.get(fd.anchor)).use { stream ->
                    try {
                        for (child in stream) {
                            check()
                            if (depth >= 32 || ++inspected > 1000) throw WorkspaceFailure("delete_limit")
                            val name = child.fileName.toString()
                            if (name.startsWith(STAGE_PREFIX, ignoreCase = true) || '/' in name || name == "." || name == "..") {
                                throw WorkspaceFailure("permission_denied")
                            }
                            val opened = openLeaf(fd, name, allowDirectory = true, read = false)
                                ?: throw WorkspaceFailure("conflict")
                            opened.use {
                                val stat = it.stat()
                                walk(Entry(name, stat.node(), OsConstants.S_ISDIR(stat.st_mode), entry), it, depth + 1)
                            }
                        }
                    } catch (_: DirectoryIteratorException) { throw WorkspaceFailure("io_error") }
                }
            }
        }
        ordered.add(entry)
    }

    private fun openExisting(parent: WorkspaceFd, entry: Entry, read: Boolean): WorkspaceFd {
        val fd = openLeaf(parent, entry.name, allowDirectory = entry.directory, read = read)
            ?: throw WorkspaceFailure("conflict")
        try {
            val stat = fd.stat()
            if (entry.inode != stat.node() || entry.directory != OsConstants.S_ISDIR(stat.st_mode)) throw WorkspaceFailure("conflict")
            return fd
        } catch (failure: Throwable) {
            fd.close()
            throw failure
        }
    }
}
