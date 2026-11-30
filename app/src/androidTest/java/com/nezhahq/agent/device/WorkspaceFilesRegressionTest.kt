package com.nezhahq.agent.device

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import com.nezhahq.agent.mcp.workspace.WorkspaceTransferredRoot
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Independent kernel probe used to distinguish an unsupported filesystem from a backend regression. */
internal fun workspaceMountIdentityAvailable(directory: File): Boolean {
    val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
    try {
        return ParcelFileDescriptor.dup(fd).use { pin ->
            runCatching { File("/proc/self/fdinfo/${pin.fd}").readLines().any {
                it.startsWith("mnt_id:") && it.substringAfter(':').trim().toLongOrNull() != null
            } }.getOrDefault(false)
        }
    } finally { Os.close(fd) }
}

@RunWith(AndroidJUnit4::class)
class WorkspaceFilesRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()
    private val claim: (() -> Unit) -> Unit = { it() }

    @Test fun checkedUploadsPreserveOriginalsAndPinReadsAcrossReplacement() = inWorkspace { directory, fs ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(directory))
        val target = File(directory, "nested/sub/file")
        val first = fs.openUpload(target.path, 3, createDirs = true).use { upload ->
            upload.write(byteArrayOf(1, 2, 3))
            upload.commit(claim = claim)
        }
        assertEquals(3L, first.size)
        assertEquals(384, Os.stat(target.path).st_mode and 511)
        if (Build.VERSION.SDK_INT < 26) {
            failure("capability_unavailable") { fs.openUpload(target.path, 3).close() }
        } else {
            failure("conflict") { fs.openUpload(target.path, 1, ifMatchSha256 = "0".repeat(64)).close() }
            Os.chmod(target.path, 416)
            fs.openDownload(target.path).use { old ->
                fs.openUpload(target.path, 1, ifMatchSha256 = first.sha256).use { upload ->
                    upload.write(byteArrayOf(4))
                    upload.commit(claim = claim)
                }
                val buffer = ByteArray(8)
                assertEquals(3, old.read(buffer))
                assertArrayEquals(byteArrayOf(1, 2, 3), buffer.copyOf(3))
                assertEquals(-1, old.read(buffer))
            }
            assertEquals(416, Os.stat(target.path).st_mode and 511)
            assertArrayEquals(byteArrayOf(4), target.readBytes())
        }
        failure("conflict") { fs.delete(target.parentFile!!.path, claim = claim) }
        assertEquals(1, fs.delete(target.path, claim = claim))
        assertEquals(1, fs.delete(target.parentFile!!.path, claim = claim))
    }

    @Test fun revokedOrInterruptedUploadsNeverReplaceUserData() = inWorkspace { directory, fs ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(directory))
        val path = File(directory, "target").path
        fs.openUpload(path, 3).use { upload ->
            upload.write(byteArrayOf(1))
            failure("conflict") { upload.commit(claim = claim) }
        }
        fs.openUpload(path, 0).use { upload ->
            failure("conflict") { upload.commit("0".repeat(64), claim) }
        }
        fs.openUpload(path, 1).use { upload ->
            upload.write(byteArrayOf(1))
            assertThrows(IllegalStateException::class.java) { upload.commit { error("revoked") } }
        }
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun finalPermitRechecksDirectoryAfterAncestryChanges() = inWorkspace { dir, fs ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(dir))
        for (delete in listOf(false, true)) {
            val child = File(dir, "child-$delete").apply { check(mkdir()) }
            val moved = File(dir, "moved-$delete")
            val target = File(child, "file")
            if (delete) target.writeText("original")
            val grant: (() -> Unit) -> Unit = { action ->
                check(child.renameTo(moved))
                check(child.mkdir())
                action()
            }
            failure("conflict") {
                if (delete) fs.delete(target.path, claim = grant)
                else fs.openUpload(target.path, 1).use {
                    it.write(byteArrayOf(1))
                    it.commit(claim = grant)
                }
            }
            assertTrue(child.listFiles()!!.isEmpty())
            if (delete) assertEquals("original", File(moved, "file").readText())
            else assertTrue(moved.listFiles()!!.isEmpty())
        }
    }

    @Test fun stageChangedWhileAwaitingTheLastPermitCannotBePublished() = inWorkspace { dir, fs ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(dir))
        val target = File(dir, "new")
        failure("conflict") {
            fs.openUpload(target.path, 1).use { upload ->
                upload.write(byteArrayOf(1))
                upload.commit { action ->
                    val stage = dir.listFiles()!!.single()
                    val mtime = stage.lastModified()
                    stage.writeBytes(byteArrayOf(2))
                    check(stage.setLastModified(mtime - 5_000))
                    action()
                }
            }
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun transferredDirectoryRejectsOtherObjectsAndRequiresItsOriginalLocalName() {
        val dedicated = File(deviceApplication.filesDir, "mcp-workspace").apply { check(isDirectory || mkdir()) }
        val sandbox = File(dedicated, "descriptor-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(sandbox))
            val root = File(sandbox, "authorized").apply { check(mkdir()) }
            val moved = File(sandbox, "moved")
            val file = File(root, "keep").apply { writeText("original") }
            val fs = WorkspaceFiles(root, dedicated)
            var permitOpen = true
            fs.preparePrivilegedDelete(file.path, { check(permitOpen) }, {}).use { pin ->
                val proof = pin.root
                permitOpen = false
                proof.verifyLocation()
                fun accept(fd: ParcelFileDescriptor, mount: Long = proof.mountId) =
                    WorkspaceTransferredRoot.take(root.path, proof.device, proof.inode, mount, fd, {})
                val regular = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val regularFd = regular.fileDescriptor
                failure("permission_denied") { accept(regular) }
                assertFalse(regularFd.valid())
                val wrongMount = proof.duplicateDescriptor()
                val wrongMountFd = wrongMount.fileDescriptor
                failure("capability_unavailable") { accept(wrongMount, proof.mountId + 1) }
                assertFalse(wrongMountFd.valid())
                accept(proof.duplicateDescriptor()).use { anchor ->
                    check(root.renameTo(moved))
                    check(root.mkdir())
                    val replacement = File(root, "keep").apply { writeText("replacement") }
                    failure("conflict") { proof.verifyLocation() }
                    failure("conflict") {
                        WorkspaceFiles.deletePinned(root.path, proof.device, proof.inode, proof.mountId, file.path,
                            false, pin.targetDevice, pin.targetInode, pin.targetUid, {}, claim, claim, anchor)
                    }
                    assertEquals("original", File(moved, "keep").readText())
                    assertEquals("replacement", replacement.readText())
                }
            }
        } finally { check(sandbox.deleteRecursively()) }
    }

    @Test fun linksAndReplacedAncestorsCannotRedirectAnUploadOrDeletion() = inWorkspace { directory, fs ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(directory))
        val outside = File(directory.parentFile, "${directory.name}-outside").apply { check(mkdir()) }
        try {
            val safe = File(outside, "safe").apply { writeText("original") }
            val alias = File(directory, "alias")
            Os.symlink(outside.path, alias.path)
            failure("permission_denied") { fs.openUpload(File(alias, "safe").path, 1).close() }
            failure("permission_denied") { fs.delete(alias.path, claim = claim) }
            Os.remove(alias.path)
            val child = File(directory, "child").apply { check(mkdir()) }
            fs.openUpload(File(child, "safe").path, 1).use { upload ->
                upload.write(byteArrayOf(8))
                check(child.renameTo(File(directory, "moved")))
                Os.symlink(outside.path, child.path)
                try { assertThrows(WorkspaceFailure::class.java) { upload.commit(claim = claim) } }
                finally { Os.remove(child.path) }
            }
            assertEquals("original", safe.readText())
            assertTrue(File(directory, "moved").listFiles()!!.isEmpty())
            if (Build.VERSION.SDK_INT >= 26) assertEquals(1, fs.delete(File(directory, "moved").path, true, claim))
            else failure("capability_unavailable") { fs.delete(File(directory, "moved").path, true, claim) }
        } finally { check(outside.deleteRecursively()) }
    }

    @Test fun recursiveDeletePreflightsTheWholeTreeAndAccountsForRevocation() = inWorkspace { dir, fs ->
        assumeTrue("Bounded traversal requires API 26 and mount IDs",
            Build.VERSION.SDK_INT >= 26 && workspaceMountIdentityAvailable(dir))
        val tree = File(dir, "tree").apply { check(mkdir()) }
        val directory = File(tree, "sub").apply { check(mkdir()) }
        val a = File(directory, "a").apply { writeText("a") }
        val b = File(directory, "b").apply { writeText("b") }
        val link = File(tree, "bad")
        Os.symlink(dir.path, link.path)
        val invalid = assertThrows(WorkspaceFailure::class.java) { fs.delete(tree.path, true, claim) }
        assertEquals(0, invalid.deletedCount)
        assertTrue(a.exists() && b.exists())
        Os.remove(link.path)
        var called = 0
        var finalCalled = false
        val partial = assertThrows(WorkspaceFailure::class.java) { fs.delete(tree.path, true, {}, { action ->
            if (++called == 2) throw WorkspaceFailure("permission_denied")
            action()
        }, { finalCalled = true; it() }) }
        assertEquals(1, partial.deletedCount)
        assertFalse(finalCalled)
        assertEquals(1, directory.listFiles()!!.size)
        assertEquals(3, fs.delete(tree.path, true, {}, claim) { finalCalled = true; it() })
        assertTrue(finalCalled)
        assertFalse(tree.exists())
    }

    @Test fun depthLimitRejectsBeforeTheFirstDeletion() = inWorkspace { dir, fs ->
        assumeTrue("Bounded traversal requires API 26 and mount IDs",
            Build.VERSION.SDK_INT >= 26 && workspaceMountIdentityAvailable(dir))
        val tree = File(dir, "tree").apply { check(mkdir()) }
        var bottom = tree
        repeat(33) { bottom = File(bottom, "d").apply { check(mkdir()) } }
        val failure = assertThrows(WorkspaceFailure::class.java) { fs.delete(tree.path, true, claim) }
        assertEquals("delete_limit", failure.message)
        assertEquals(0, failure.deletedCount)
        assertTrue(bottom.isDirectory)
    }

    @Test fun itemLimitCountsTheRequestedDirectoryBeforeAnyRemoval() = inWorkspace { dir, fs ->
        assumeTrue("Bounded traversal requires API 26 and mount IDs",
            Build.VERSION.SDK_INT >= 26 && workspaceMountIdentityAvailable(dir))
        val tree = File(dir, "tree").apply { check(mkdir()) }
        repeat(1000) { check(File(tree, "leaf-$it").createNewFile()) }
        val failure = assertThrows(WorkspaceFailure::class.java) { fs.delete(tree.path, true, claim) }
        assertEquals("delete_limit", failure.message)
        assertEquals(0, failure.deletedCount)
        assertEquals(1000, tree.listFiles()!!.size)
    }

    @Test fun creationAuthorizationIsRequiredForEachMissingParent() = inWorkspace { dir, _ ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(dir))
        var calls = 0
        val fs = WorkspaceFiles(dir, dir) { mkdir ->
            if (++calls == 2) throw WorkspaceFailure("permission_denied")
            mkdir()
        }
        val target = File(dir, "first/second/file")
        failure("permission_denied") { fs.openUpload(target.path, 0, createDirs = true).close() }
        assertTrue(File(dir, "first").isDirectory)
        assertFalse(File(dir, "first/second").exists())
    }

    @Test fun multiplyLinkedLeavesCannotBeReadOrDeleted() = inWorkspace { directory, fs ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(directory))
        val original = File(directory, "original").apply { writeText("old") }
        val link = File(directory, "another-name")
        try { Os.link(original.path, link.path) } catch (failure: ErrnoException) {
            if (failure.errno != OsConstants.EACCES && failure.errno != OsConstants.EPERM) throw failure
            assumeTrue("The device denies hard-link creation to this application UID", false)
        }
        failure("permission_denied") { fs.openDownload(link.path).close() }
        failure("permission_denied") { fs.delete(link.path, claim = claim) }
        assertEquals("old", original.readText())
    }

    @Test fun missingMountEvidenceRefusesReadWriteAndDelete() = inWorkspace { dir, fs ->
        assumeTrue("The kernel does expose directory mount IDs", !workspaceMountIdentityAvailable(dir))
        val old = File(dir, "old").apply { writeText("original") }
        // Use an existing parent + file. Neither missing input nor an unrelated permission can
        // satisfy the capability_unavailable assertions in this unsupported branch.
        failure("capability_unavailable") { fs.openDownload(old.path).close() }
        failure("capability_unavailable") { fs.openUpload(old.path, 0).close() }
        failure("capability_unavailable") { fs.delete(old.path, claim = claim) }
        assertEquals("original", old.readText())
        assertEquals(listOf(old), dir.listFiles()!!.toList())
    }

    @Test fun recoveryRequiresARegisteredNameAndMatchingParentAndFileIdentity() = inWorkspace { dir, fs ->
        assumeTrue("The kernel does not expose directory mount IDs", workspaceMountIdentityAvailable(dir))
        fs.recoverStaging()
        val state = File(dir.parentFile, ".nezha-mcp-stage-registry/0.state")
        val file = File(dir, ".nezha-mcp-stage-${UUID.randomUUID()}").apply { writeText("partial") }
        val unrelated = File(dir, ".nezha-mcp-stage-${UUID.randomUUID()}").apply { writeText("other") }
        val parentStat = Os.stat(dir.path)
        val fileStat = Os.stat(file.path)
        fun record(inode: Long) = DataOutputStream(state.outputStream()).use {
            it.writeInt(1)
            it.writeUTF(dir.path)
            it.writeUTF(File(dir, "destination").path)
            it.writeUTF(file.name)
            it.writeLong(parentStat.st_dev)
            it.writeLong(parentStat.st_ino)
            it.writeLong(fileStat.st_dev)
            it.writeLong(inode)
        }
        record(fileStat.st_ino + 1)
        failure("conflict") { fs.recoverStaging() }
        assertTrue(file.exists())
        record(fileStat.st_ino)
        Os.chmod(file.path, 0)
        fs.recoverStaging()
        assertFalse(file.exists())
        assertTrue(unrelated.exists())
        record(fileStat.st_ino)
        fs.recoverStaging()
        assertFalse(state.exists())
        val transferred = File(dir, ".nezha-mcp-stage-${UUID.randomUUID()}").apply { writeText("pending") }
        val owned = Os.stat(transferred.path)
        fun helperRecord(finalUid: Int) = DataOutputStream(state.outputStream()).use {
            it.writeInt(2)
            it.writeUTF(dir.path)
            it.writeUTF(File(dir, "replacement").path)
            it.writeUTF(transferred.name)
            it.writeLong(parentStat.st_dev)
            it.writeLong(parentStat.st_ino)
            it.writeLong(owned.st_dev)
            it.writeLong(owned.st_ino)
            it.writeInt(finalUid)
            it.writeInt(2000)
        }
        helperRecord(-1)
        failure("conflict") { fs.recoverStaging() }
        assertTrue(transferred.exists())
        helperRecord(owned.st_uid)
        fs.recoverStaging()
        assertFalse(transferred.exists())
        assertTrue(unrelated.exists())
        fs.openUpload(File(dir, "active").path, 0).use { upload ->
            fs.recoverStaging()
            assertEquals(0L, upload.commit(claim = claim).size)
        }
    }

    private fun failure(expected: String, block: () -> Unit) {
        assertEquals(expected, assertThrows(WorkspaceFailure::class.java) { block() }.message)
    }

    private fun inWorkspace(block: (File, WorkspaceFiles) -> Unit) {
        val sandbox = File(deviceApplication.cacheDir, "r2-fs-${UUID.randomUUID()}").apply { check(mkdir()) }
        val privateRoot = File(sandbox, "workspace").apply { check(mkdir()) }
        try { block(privateRoot, WorkspaceFiles(privateRoot, privateRoot)) }
        finally { check(sandbox.deleteRecursively()) }
    }
}
