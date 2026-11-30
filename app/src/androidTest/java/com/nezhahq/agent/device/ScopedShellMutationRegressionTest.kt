package com.nezhahq.agent.device

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Open
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol.Operation
import com.nezhahq.agent.mcp.privileged.ScopedReadProtocol.Binding
import com.nezhahq.agent.mcp.transport.HelperLaunchSpec
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import kotlinx.coroutines.runBlocking
import com.nezhahq.agent.mcp.transport.HelperProtocol
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScopedShellMutationRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun shellMutationUsesAuthenticatedRootDescriptorOrRejectsBeforeUnlink() {
        assumeTrue("Bidirectional shell instrumentation requires API 31", Build.VERSION.SDK_INT >= 31)
        inFixture { directory, target ->
            assumeTrue("Application mount identity unavailable", workspaceMountIdentityAvailable(directory))
            val dedicated = File(deviceApplication.filesDir, "mcp-workspace").apply { check(isDirectory || mkdir()) }
            val files = WorkspaceFiles(directory, dedicated)
            val launcher = ScopedRootMutationRegressionTest.AvdHelperLauncher(2000)
            val operations = PrivilegedWorkspaceMutations(launcher, null)
            var acknowledged = 0
            val result = runBlocking {
                runCatching { operations.delete(files, target.path, false, {}, { it() }, { it() }, { acknowledged++ },
                    { fail("Unexpected unconfirmed delete") }, {}) }
            }
            val failure = result.exceptionOrNull()
            if (failure == null) {
                assertEquals(1, result.getOrThrow())
                assertEquals(1, acknowledged)
                assertFalse(target.exists())
                Log.i("DeviceRegression", "scoped-v4 app/shell transferred fd: confirmed delete")
            } else {
                assertTrue("Unexpected helper failure: $failure", failure is WorkspaceFailure &&
                    failure.message in setOf("permission_denied", "capability_unavailable", "timeout"))
                assertEquals(0, acknowledged)
                assertEquals("synthetic-v4", target.readText())
                Log.i("DeviceRegression", "scoped-v4 app/shell fd handoff refused: ${failure.message}")
            }
        }
    }

    @Test fun directOpenWithoutTheRootDescriptorCannotRemoveAFixture() {
        assumeTrue("Bidirectional shell instrumentation requires API 31", Build.VERSION.SDK_INT >= 31)
        inFixture { directory, target ->
            WorkspaceFiles(directory).pinDownloadRoot().use { pin ->
                val stat = Os.stat(target.path)
                val open = Open(Binding(pin.path, target.name, pin.device, pin.inode, pin.mountId), Operation.DELETE,
                    targetDevice = stat.st_dev, targetInode = stat.st_ino, targetUid = stat.st_uid)
                val nonce = HelperProtocol.nonce()
                val launcher = ScopedRootMutationRegressionTest.AvdHelperLauncher(2000)
                runBlocking {
                    launcher.launch(HelperLaunchSpec(nonce, 15000, scopedMutation = true)).use { lease ->
                        val reader = HelperProtocol.Reader(lease.stdout)
                        val hello = HelperProtocol.decodeHello(reader.payload(reader.header(setOf(Kind.HELLO))))
                        assertTrue(hello.verified(nonce, 2000, HelperProtocol.SCOPED_MUTATION_VERSION))
                        HelperProtocol.Writer(lease.stdin).frame(Kind.MUT_OPEN, ScopedMutationProtocol.encode(open))
                        lease.stdin.close()
                        assertEquals(-1, lease.stdout.read())
                    }
                }
                assertEquals("synthetic-v4", target.readText())
            }
        }
    }

    @RequiresApi(31)
    private fun inFixture(block: (File, File) -> Unit) {
        val resolver = deviceApplication.contentResolver
        val relative = "${Environment.DIRECTORY_DOWNLOADS}/nezha-v4-${UUID.randomUUID()}"
        val directory = File(Environment.getExternalStorageDirectory(), relative)
        val target = File(directory, "sample.txt")
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, target.name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "$relative/")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val record = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(record)).use { it.write("synthetic-v4".toByteArray()) }
            resolver.update(record, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            block(directory, target)
        } finally {
            resolver.delete(record, null, null)
            if (directory.exists()) assertTrue("Fixture directory was not empty", directory.delete())
        }
    }

}
