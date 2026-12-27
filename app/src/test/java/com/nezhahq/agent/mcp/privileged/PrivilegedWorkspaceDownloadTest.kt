package com.nezhahq.agent.mcp.privileged

import com.google.protobuf.ByteString
import com.nezhahq.agent.mcp.transport.*
import com.nezhahq.agent.mcp.transport.HelperProtocol.Kind
import com.nezhahq.agent.mcp.workspace.WorkspaceFailure
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

class PrivilegedWorkspaceDownloadTest {
    private val binding = ScopedReadProtocol.Binding("/storage/emulated/0/download/work", "nested/中文", 12, 70, 103)
    private val content = "fixture\n中文".toByteArray()

    @Test fun readIsBoundToOneRootAndReturnsTheHashOfDeliveredBytes() = runBlocking {
        for (backend in listOf(HelperBackend.ROOT, HelperBackend.SHIZUKU)) {
            val fixture = FakeLauncher(backend)
            val frames = mutableListOf<ByteString>()
            val result = PrivilegedWorkspaceDownload(fixture, null).exchange(binding,
                { data, authorize -> authorize(); frames += data }, {}, {}, { check, owner -> check(); owner.close() })
            assertEquals("NZTD", frames.first().substring(0, 4).toStringUtf8())
            assertArrayEquals(content, frames.last().substring(12).toByteArray())
            assertEquals("NZTO", result.substring(0, 4).toStringUtf8())
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(content), result.substring(12).toByteArray())
            val reader = HelperProtocol.Reader(ByteArrayInputStream(fixture.request.toByteArray()))
            assertEquals(binding, ScopedReadProtocol.decode(reader.payload(reader.header(setOf(Kind.READ_OPEN)))))
            assertTrue(fixture.closed)
            fixture.diagnostic.awaitRead()
        }
    }

    @Test fun legacyHelloWrongUidAndMissingProcessIdentityNeverReceiveAPath() = runBlocking {
        val invalid: List<(HelperProtocol.Hello) -> HelperProtocol.Hello> = listOf(
            { it.copy(version = HelperProtocol.VERSION) }, { it.copy(uid = 10213) }, { it.copy(startTimeTicks = 0) },
            { it.copy(nonce = ByteArray(32)) }
        )
        for (change in invalid) {
            val fixture = FakeLauncher(HelperBackend.ROOT, change)
            val failure = runCatching { PrivilegedWorkspaceDownload(fixture, null).exchange(binding,
                { _, _ -> error("unexpected data") }, {}, {}, { _, _ -> error("unexpected completion") }) }.exceptionOrNull()
            assertTrue(failure is WorkspaceFailure)
            assertEquals(0, fixture.request.size())
            assertTrue(fixture.closed)
            fixture.diagnostic.awaitRead()
        }
    }

    @Test fun anotherLaunchCannotReplaceOurCapturedBackendAndApplicationLeaseIsRejected() = runBlocking {
        val captured = FakeLauncher(HelperBackend.SHIZUKU)
        val concurrent = object : HelperLauncher {
            override val backend = HelperBackend.ROOT
            override suspend fun launch(spec: HelperLaunchSpec) = captured.launch(spec)
        }
        val ok = PrivilegedWorkspaceDownload(concurrent, null).exchange(binding, { _, auth -> auth() },
            {}, {}, { auth, owner -> auth(); owner.close() })
        assertEquals("NZTO", ok.substring(0, 4).toStringUtf8())
        val ordinary = FakeLauncher(HelperBackend.APPLICATION)
        assertTrue(runCatching {
            PrivilegedWorkspaceDownload(ordinary, null).exchange(binding, { _, _ -> error("unexpected data") },
                {}, {}, { _, _ -> error("unexpected terminal") })
        }.exceptionOrNull() is WorkspaceFailure)
        assertEquals(0, ordinary.request.size())
    }

    @Test fun revocationWhileDataAwaitsDeliveryClosesTheLeaseAndCannotResume() = runBlocking {
        val fixture = FakeLauncher(HelperBackend.SHIZUKU)
        val waiting = CompletableDeferred<Unit>()
        val entered = async {
            runCatching {
                PrivilegedWorkspaceDownload(fixture, null).exchange(binding, { frame, authorize ->
                    if (frame.substring(0, 4).toStringUtf8() == "NZTC") {
                        waiting.complete(Unit)
                        awaitCancellation()
                    }
                    authorize()
                }, {}, {}, { _, _ -> error("unexpected completion") })
            }
        }
        withTimeout(2000) { waiting.await() }
        fixture.revoke?.invoke()
        val failure = withTimeout(2000) { entered.await().exceptionOrNull() }
        assertEquals("permission_denied", failure?.message)
        assertTrue(fixture.closed)
    }

    @Test fun bindingRejectsTraversalAbsoluteChildrenMalformedTextAndTrailingData() {
        for (child in listOf("", "../private", "/elsewhere", "a/../b", "a//b", "a/\uD800")) {
            assertTrue(runCatching { ScopedReadProtocol.encode(binding.copy(relative = child)) }.isFailure)
        }
        val encoded = ScopedReadProtocol.encode(binding)
        assertTrue(runCatching { ScopedReadProtocol.decode(encoded + 1.toByte()) }.isFailure)
        assertTrue(runCatching { ScopedReadProtocol.decode(encoded.copyOf().also { it[it.lastIndex] = -1 }) }.isFailure)
    }

    @Test fun partialMissingAndExcessiveDataCannotProduceSuccess() = runBlocking {
        val tails: List<(HelperProtocol.Writer) -> Unit> = listOf(
            { it.frame(Kind.READ_END, ByteArray(0)) },
            { it.frame(Kind.READ_DATA, content) },
            { it.frame(Kind.READ_DATA, content + 7.toByte()) },
            { it.frame(Kind.READ_ERROR, byteArrayOf(1)) }
        )
        for (tail in tails) {
            val fixture = FakeLauncher(HelperBackend.SHIZUKU, tail = tail)
            val failure = runCatching {
                PrivilegedWorkspaceDownload(fixture, null).exchange(binding, { _, authorize -> authorize() },
                    {}, {}, { _, _ -> throw AssertionError("Unexpected success permit") })
            }.exceptionOrNull()
            assertTrue(failure is Exception)
            assertTrue(fixture.closed)
            fixture.diagnostic.awaitRead()
        }
    }

    @Test fun finalAuthorizationSurvivesClosingThePipeButCannotSurviveRevocation() = runBlocking {
        val fixture = FakeLauncher(HelperBackend.SHIZUKU)
        lateinit var authorizeFinal: () -> Unit
        lateinit var finalPermit: AutoCloseable
        PrivilegedWorkspaceDownload(fixture, null).exchange(binding, { _, check -> check() }, {}, {}, { check, owner ->
            authorizeFinal = check
            finalPermit = owner
        })
        assertTrue(fixture.closed)
        try {
            authorizeFinal()
            fixture.authorityLive = false
            assertEquals("permission_denied", runCatching { authorizeFinal() }.exceptionOrNull()?.message)
        } finally {
            finalPermit.close()
        }
    }

    private inner class FakeLauncher(
        override val backend: HelperBackend,
        private val change: (HelperProtocol.Hello) -> HelperProtocol.Hello = { it },
        private val tail: (HelperProtocol.Writer) -> Unit = {
            it.frame(Kind.READ_DATA, content)
            it.frame(Kind.READ_END, ByteArray(0))
        }
    ) : HelperLauncher {
        val request = ByteArrayOutputStream()
        val diagnostic = TestHelperStderr()
        var closed = false
        var authorityLive = true
        @Volatile var revoke: (() -> Unit)? = null
        override suspend fun launch(spec: HelperLaunchSpec): HelperProcessLease {
            assertTrue(spec.scopedDownload)
            val uid = if (backend == HelperBackend.ROOT) 0 else 2000
            val hello = change(HelperProtocol.Hello(3, spec.nonce, uid, uid, 123, 123, 456))
            val output = ByteArrayOutputStream().also {
                val frames = HelperProtocol.Writer(it)
                frames.frame(Kind.HELLO, HelperProtocol.encodeHello(hello))
                frames.frame(Kind.READ_SIZE, ByteBuffer.allocate(8).putLong(content.size.toLong()).array())
                tail(frames)
            }
            return object : HelperProcessLease {
                override val backend = this@FakeLauncher.backend
                override val expectedUid = uid
                override val stdout = ByteArrayInputStream(output.toByteArray())
                override val stdin = request
                override val stderr = diagnostic
                override fun acceptIdentity(hello: HelperProtocol.Hello) { assertEquals(uid, hello.uid) }
                override fun requireReadGrant() { check(!closed) }
                override fun retainReadGrant() = object : HelperReadGrant {
                    override fun requireLive() {
                        if (!authorityLive) throw HelperFailure(com.nezhahq.agent.core.mcp.McpBusinessError(
                            com.nezhahq.agent.core.mcp.McpErrorCode.PERMISSION_DENIED, "permission_denied"
                        ))
                    }
                    override fun close() = Unit
                }
                override fun observeReadRevocation(listener: () -> Unit): AutoCloseable {
                    revoke = listener
                    return AutoCloseable { revoke = null }
                }
                override fun close() { closed = true }
            }
        }
    }
}
