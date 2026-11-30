package com.nezhahq.agent.device

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.privileged.PrivilegedWorkspaceMutations
import com.nezhahq.agent.mcp.privileged.ScopedMutationProtocol
import com.nezhahq.agent.mcp.privileged.ScopedReadProtocol
import com.nezhahq.agent.mcp.privileged.WorkspaceRootSender
import com.nezhahq.agent.mcp.transport.ApplicationHelperLauncher
import com.nezhahq.agent.mcp.transport.HelperBackend
import com.nezhahq.agent.mcp.transport.HelperLaunchSpec
import com.nezhahq.agent.mcp.transport.HelperLauncher
import com.nezhahq.agent.mcp.transport.HelperProcessLease
import com.nezhahq.agent.mcp.transport.HelperProtocol
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.transport.HelperReadGrant
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import com.nezhahq.agent.mcp.workspace.WorkspaceFiles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScopedRootMutationRegressionTest {
    @get:Rule val evidence = DeviceEvidenceRule()

    @Test fun rootPublishesWriteAndMultiChunkUploadAndReclaimsPartialStage() {
        assumeTrue("Uses the dedicated userdebug AVD's built-in su",
            Build.VERSION.SDK_INT >= 31 && Build.HARDWARE == "ranchu" && Build.TYPE == "userdebug")
        exerciseRoot()
    }

    @RequiresApi(31)
    private fun exerciseRoot() = runBlocking {
        val workspace = File(deviceApplication.filesDir, "mcp-workspace").apply { check(isDirectory || mkdir()) }
        val root = File(workspace, "fixture-${UUID.randomUUID()}").apply { check(mkdir()) }
        val file = File(root, "sample.bin")
        val files = WorkspaceFiles(root, workspace)
        val operations = PrivilegedWorkspaceMutations(AvdHelperLauncher(0), null)
        try {
            val stat = Os.stat(root.path)
            val own = ParcelFileDescriptor.open(root, ParcelFileDescriptor.MODE_READ_ONLY).use { dir ->
                val id = File("/proc/self/fdinfo/${dir.fd}").readLines().single { it.startsWith("mnt_id:") }
                    .substringAfter(':').trim().toLong()
                listOf(stat.st_dev, stat.st_ino, id)
            }
            val su = rootIdentity(root)
            Log.i("DeviceRegression", "scoped-v4 dedicated dev/inode/mount: app=$own default-su=$su")
            val text = "测试和上传".toByteArray()
            val first = operations.upload(files, file.path, text.size.toLong(), 384, false, null, null, false,
                {}, { ByteString.copyFrom(text) }, {}, {}, { it() })
            assertEquals(text.size.toLong(), first.size)
            assertEquals(sha(text), first.sha256)
            assertArrayEquals(text, file.readBytes())
            assertEquals(Process.myUid(), Os.stat(file.path).st_uid)
            assertEquals(384, Os.stat(file.path).st_mode and 511)

            val bytes = ByteArray(169_137) { (it % 251).toByte() }
            val frames = listOf(ByteString.copyFrom(bytes, 0, 91_113),
                ByteString.copyFrom(bytes, 91_113, bytes.size - 91_113)).iterator()
            var ready = false
            var progress = 0
            val receipt = operations.upload(files, file.path, bytes.size.toLong(), null, false, first.sha256,
                sha(bytes), true, { ready = true }, { assertTrue(ready); frames.next() }, { progress++ }, {}, { it() })
            assertEquals(2, progress)
            assertEquals(bytes.size.toLong(), receipt.size)
            assertEquals(sha(bytes), receipt.sha256)
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(Process.myUid(), Os.stat(file.path).st_uid)

            var partial = true
            val failure = runCatching {
                operations.upload(files, file.path, bytes.size.toLong(), null, false, null, null, true,
                    {}, { if (partial) { partial = false; ByteString.copyFrom(text) } else null }, {}, {}, { it() })
            }.exceptionOrNull()
            assertTrue("Expected a truncated upload: $failure", failure is WorkspaceFailure)
            assertEquals("unexpected_eof", failure?.message)
            assertArrayEquals(bytes, file.readBytes())
            files.recoverStaging()
            assertEquals(listOf(file), checkNotNull(root.listFiles()).toList())
            var removed = 0
            val deleted = operations.delete(files, file.path, false, {}, { it() }, { it() }, { removed++ },
                { fail("Unexpected unconfirmed delete") }, {})
            assertEquals(1, deleted)
            assertEquals(1, removed)
            assertFalse(file.exists())
            rejectWrongOwner(files, file)
            assertTrue(checkNotNull(root.listFiles()).isEmpty())
            Log.i("DeviceRegression", "scoped-v4 app/root transferred fd: write, upload, EOF cleanup and confirmed delete")
        } finally {
            check(root.deleteRecursively())
        }
    }

    @RequiresApi(31)
    private suspend fun rejectWrongOwner(files: WorkspaceFiles, file: File) {
        val nonce = HelperProtocol.nonce()
        AvdHelperLauncher(0).launch(HelperLaunchSpec(nonce, 15000, scopedMutation = true)).use { lease ->
            val reader = HelperProtocol.Reader(lease.stdout)
            val writer = HelperProtocol.Writer(lease.stdin)
            val hello = HelperProtocol.decodeHello(reader.payload(reader.header(setOf(Kind.HELLO))))
            assertTrue(hello.verified(nonce, 0, HelperProtocol.SCOPED_MUTATION_VERSION))
            lease.acceptIdentity(hello)
            lateinit var binding: ScopedReadProtocol.Binding
            val prepared = files.preparePrivilegedUpload(file.path, 0, false, {}, { root ->
                binding = ScopedReadProtocol.Binding(root.path, file.name, root.device, root.inode, root.mountId)
                WorkspaceRootSender.send(root, binding, hello, { pin ->
                    writer.frame(Kind.MUT_PIN, ScopedMutationProtocol.encodePin(pin))
                }, lease::requireReadGrant, lease::beforeRequest)
                reader.payload(reader.header(setOf(Kind.MUT_PIN_OK)))
            }) { _, _ -> error("Unexpected stale fixture") }
            lease.retainMutationPin(prepared)
            val bad = ScopedMutationProtocol.Open(binding, ScopedMutationProtocol.Operation.WRITE,
                stage = ScopedMutationProtocol.Stage(checkNotNull(prepared.stageName)), newOwnerUid = 0)
            writer.frame(Kind.MUT_OPEN, ScopedMutationProtocol.encode(bad))
            val result = reader.payload(reader.header(setOf(Kind.MUT_ERROR)))
            assertEquals("conflict", ScopedMutationProtocol.failure(result).message)
        }
    }

    @RequiresApi(31)
    private fun rootIdentity(root: File): List<Long> {
        val expected = File(deviceApplication.filesDir, "mcp-workspace")
        check(root.parentFile == expected && root.name.matches(Regex("fixture-[a-f0-9-]{36}")) && '\'' !in root.path)
        val script = """
            exec 3<'${root.path}' || exit 1
            meta=${'$'}(stat -L -c '%d %i' /proc/${'$'}${'$'}/fd/3) || exit 1
            mount=missing
            while read -r key value rest; do
                if [ "${'$'}key" = 'mnt_id:' ]; then mount=${'$'}value; break; fi
            done </proc/self/fdinfo/3
            echo "${'$'}meta ${'$'}mount"
        """.trimIndent() + "\n"
        val pipes = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("/system/xbin/su 0 /system/bin/sh")
        ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { input ->
            ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { it.write(script.toByteArray()) }
            return checkNotNull(input.readLine()).split(' ').map { it.toLong() }.also { check(it.size == 3) }
        }
    }

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    /** The AVD's built-in su starts the production helper in its ordinary mount namespace.
     * The protocol, descriptor pins, journal, checks and receipts are production code. */
    @RequiresApi(31)
    internal class AvdHelperLauncher(private val uid: Int) : HelperLauncher {
        override val backend = if (uid == 0) HelperBackend.ROOT else HelperBackend.SHIZUKU
        override suspend fun launch(spec: HelperLaunchSpec): HelperProcessLease {
            check(spec.scopedMutation)
            val apk = deviceApplication.applicationInfo.sourceDir
            check(apk.none(Char::isWhitespace))
            check(uid == 0 || uid == 2000)
            val prefix = if (uid == 0) "/system/xbin/su 0 " else ""
            val command = "${prefix}/system/bin/env CLASSPATH=$apk /system/bin/app_process " +
                "/system/bin ${ApplicationHelperLauncher.HELPER_MAIN} " +
                "${HelperProtocol.nonceArgument(spec.nonce)} /system/bin /data/local/tmp 15000 ${HelperProtocol.SCOPED_MUTATION_ARGUMENT}"
            val pipes = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw(command)
            return object : HelperProcessLease {
                override val backend = if (uid == 0) HelperBackend.ROOT else HelperBackend.SHIZUKU
                override val expectedUid = uid
                private val trace = ByteArrayOutputStream()
                override val stdout = object : FilterInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipes[0])) {
                    override fun read(): Int = super.read().also { if (it >= 0) trace.write(it) }
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                        super.read(bytes, offset, length).also { if (it > 0) trace.write(bytes, offset, it) }
                }
                override val stdin = ParcelFileDescriptor.AutoCloseOutputStream(pipes[1])
                override val stderr = ByteArrayInputStream(ByteArray(0))
                private var accepted = false
                private var pin: AutoCloseable? = null
                override fun acceptIdentity(hello: HelperProtocol.Hello) {
                    check(hello.verified(spec.nonce, expectedUid, HelperProtocol.SCOPED_MUTATION_VERSION))
                    accepted = true
                }
                override fun requireReadGrant() { check(accepted) }
                override fun beforeRequest() { check(accepted) }
                override fun retainReadGrant(): HelperReadGrant = error("Read-only fixture operation")
                override fun observeReadRevocation(listener: () -> Unit) = AutoCloseable {}
                override fun retainMutationPin(pin: AutoCloseable) { check(this.pin == null); this.pin = pin }
                override fun close() {
                    try {
                        stdin.close()
                        val buffer = ByteArray(128)
                        stdout.use { while (it.read(buffer) >= 0) { /* Wait for the helper to exit. */ } }
                    } finally {
                        try {
                            val source = ByteArrayInputStream(trace.toByteArray())
                            val reader = HelperProtocol.Reader(source)
                            val events = mutableListOf<String>()
                            val replies = setOf(Kind.HELLO, Kind.UNAVAILABLE, Kind.MUT_PIN_OK, Kind.MUT_RECOVERED,
                                Kind.MUT_RECOVER_FAILED, Kind.MUT_STAGE, Kind.MUT_READY, Kind.MUT_GATE,
                                Kind.MUT_APPLIED, Kind.MUT_DONE, Kind.MUT_ERROR)
                            while (source.available() > 0) {
                                val header = reader.header(replies)
                                val data = reader.payload(header)
                                events += if (header.kind == Kind.MUT_ERROR)
                                    "MUT_ERROR(${ScopedMutationProtocol.failure(data).message})" else header.kind.name
                            }
                            Log.i("DeviceRegression", "scoped-v4 UID$uid helper frames: $events")
                        } finally { pin?.close() }
                    }
                }
            }
        }
    }
}
