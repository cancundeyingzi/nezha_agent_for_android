package com.nezhahq.agent.device

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nezhahq.agent.mcp.privileged.ScopedReadProtocol
import com.nezhahq.agent.mcp.transport.ApplicationHelperLauncher
import com.nezhahq.agent.mcp.transport.HelperProtocol
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/** The test runner supplies a shell-UID process, not a Shizuku Manager permission grant. */
@RunWith(AndroidJUnit4::class)
class ScopedShellDownloadRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun shellUidReadsTheSingleSyntheticDownloadFromItsVerifiedRoot() {
        assumeTrue("Bidirectional shell instrumentation requires API 31", Build.VERSION.SDK_INT >= 31)
        runScopedRead()
    }

    @RequiresApi(31)
    private fun runScopedRead() {
        val app = deviceApplication
        val downloads = Environment.DIRECTORY_DOWNLOADS
        val relative = "$downloads/nezha-r2-fixture-${UUID.randomUUID()}"
        val directory = File(Environment.getExternalStorageDirectory(), relative)
        val name = "sample.txt"
        val bytes = "fixture / 中文".toByteArray()
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "$relative/")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val record = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(record)).use { it.write(bytes) }
            resolver.update(record, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            assumeTrue("Application cannot verify the selected mount", workspaceMountIdentityAvailable(directory))
            WorkspaceFiles(directory).pinDownloadRoot().use { pin ->
                val binding = ScopedReadProtocol.Binding(pin.path, name, pin.device, pin.inode, pin.mountId)
                val nonce = HelperProtocol.nonce()
                val apk = app.applicationInfo.sourceDir
                check(apk.none(Char::isWhitespace))
                // Fixed entry, UID and generated nonce. The filename and authority travel only in the binary frame.
                val command = "/system/bin/env CLASSPATH=$apk /system/bin/app_process /system/bin " +
                    "${ApplicationHelperLauncher.HELPER_MAIN} ${HelperProtocol.nonceArgument(nonce)} " +
                    "/system/bin /data/local/tmp 10000 ${HelperProtocol.SCOPED_READ_ARGUMENT}"
                val pipes = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw(command)
                ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).use { source ->
                    ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { control ->
                        val reader = HelperProtocol.Reader(source)
                        val hello = HelperProtocol.decodeHello(reader.payload(reader.header(setOf(Kind.HELLO))))
                        assertTrue(hello.verified(nonce, 2000, HelperProtocol.SCOPED_READ_VERSION))
                        assertTrue(hello.startTimeTicks > 0)
                        HelperProtocol.Writer(control).frame(Kind.READ_OPEN, ScopedReadProtocol.encode(binding))
                        val header = reader.header(setOf(Kind.READ_SIZE, Kind.READ_ERROR))
                        val value = reader.payload(header)
                        if (header.kind == Kind.READ_ERROR) {
                            val error = ScopedReadProtocol.error(value.single())
                            assumeTrue("Selected root is unavailable across UID/mount views: $error",
                                error != "capability_unavailable" && error != "permission_denied")
                            fail("Unexpected helper rejection: $error")
                        }
                        assertEquals(bytes.size.toLong(), ByteBuffer.wrap(value).long)
                        val result = ByteArrayOutputStream()
                        while (true) {
                            val next = reader.header(setOf(Kind.READ_DATA, Kind.READ_END))
                            val data = reader.payload(next)
                            if (next.kind == Kind.READ_END) break
                            assertTrue(result.size() + data.size <= bytes.size)
                            result.write(data)
                        }
                        assertArrayEquals(bytes, result.toByteArray())
                    }
                }
            }
        } finally {
            resolver.delete(record, null, null)
            if (directory.exists()) assertTrue("Generated fixture directory was not removed", directory.delete())
        }
    }
}
