package com.nezhahq.agent.executor

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UploadTargetPathTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun danglingRelativeTargetRetainsQuotesUnicodeAndTrailingNewline() {
        val alias = File(temporary.root, "alias")
        val destination = "target '中文\n"
        val target = File(temporary.root, destination)
        val inspected = mutableListOf<File>()
        val resolved = resolveUploadTarget(alias, { it.absoluteFile.normalize() }, ::requireHostParent) { path ->
            inspected += path
            if (path == alias) destination else null
        }
        assertEquals(target, resolved)
        assertEquals(setOf(alias, target), inspected.toSet())
    }

    @Test fun relativeAndAbsoluteLinksInAChainUseTheContainingDirectory() {
        val alias = File(temporary.root, "alias")
        val middle = File(temporary.root, "middle")
        val target = File(temporary.newFolder("other"), "target")
        temporary.newFolder("nested")
        val resolved = resolveUploadTarget(alias, { it.absoluteFile.normalize() }, ::requireHostParent) { path ->
            when (path) {
                alias -> "nested/../middle"
                middle -> target.absolutePath
                else -> null
            }
        }
        assertEquals(target, resolved)
    }

    @Test fun rawLeafAndCanonicalAliasAreInspectedWithoutScanningAncestors() {
        val alias = File(temporary.root, "alias")
        val target = File(temporary.root, "target")
        val inspected = mutableListOf<File>()
        assertEquals(target, resolveUploadTarget(alias, { target }, ::requireHostParent) { inspected += it; null })
        assertEquals(listOf(alias, target), inspected)
    }

    @Test fun cyclesAndAnUnendingLinkChainFailWithBoundedWork() {
        val alias = File(temporary.root, "alias")
        assertTrue(runCatching { resolveUploadTarget(alias, { it.absoluteFile.normalize() }, ::requireHostParent) { "alias" } }
            .exceptionOrNull() is IOException)
        var inspected = 0
        assertTrue(runCatching {
            resolveUploadTarget(File(temporary.root, "0"), { it.absoluteFile.normalize() }, ::requireHostParent) {
                inspected++
                (it.name.toInt() + 1).toString()
            }
        }.exceptionOrNull() is IOException)
        assertTrue("An endless chain must stop after bounded leaf inspections", inspected in 1..41)
    }

    @Test fun unreadableTargetsAndMissingParentErrorsCannotBecomeOrdinaryLeaves() {
        val alias = File(temporary.root, "alias")
        for (message in listOf("permission denied", "missing parent", "not a directory")) {
            val failure = IOException(message)
            assertSame(failure, runCatching {
                resolveUploadTarget(alias, { it.absoluteFile.normalize() }, ::requireHostParent) { throw failure }
            }.exceptionOrNull())
        }
        val canonicalFailure = IOException("unreadable canonical path")
        assertSame(canonicalFailure, runCatching {
            resolveUploadTarget(alias, { throw canonicalFailure }, ::requireHostParent) { null }
        }.exceptionOrNull())
    }

    @Test fun rawParentIsCheckedBeforeCanonicalizationInitiallyAndAfterFollowingALink() {
        val alias = File(temporary.root, "alias")
        val unresolved = File(temporary.root, "missing/../target")
        val rawParent = checkNotNull(unresolved.parentFile)
        for (viaLink in listOf(false, true)) {
            val canonicalized = mutableListOf<File>()
            val checked = mutableListOf<File>()
            val failure = IOException("missing raw parent")
            assertSame(failure, runCatching {
                resolveUploadTarget(if (viaLink) alias else unresolved, canonicalize = {
                    canonicalized += it
                    it.absoluteFile.normalize()
                }, requireParent = {
                    checked += it
                    if (it == rawParent) throw failure
                    requireHostParent(it)
                }, finalLink = { if (it == alias) "missing/../target" else null })
            }.exceptionOrNull())
            assertTrue(canonicalized.isEmpty())
            assertEquals(if (viaLink) listOf(temporary.root, rawParent) else listOf(rawParent), checked)
        }
    }

    @Test fun eagerCanonicalizationCannotHideTheOriginalLeafLinksInvalidDestination() {
        val alias = File(temporary.root, "alias")
        val foldedTarget = File(temporary.root, "target").apply { writeText("original") }
        val rawDestination = File(temporary.root, "missing/../target")
        val rawParent = checkNotNull(rawDestination.parentFile)
        val canonicalized = mutableListOf<File>()
        val inspected = mutableListOf<File>()
        val failure = IOException("missing original link destination parent")
        assertSame(failure, runCatching {
            resolveUploadTarget(alias, canonicalize = {
                // Android 6 may resolve alias straight to target, hiding missing/.. entirely.
                canonicalized += it
                if (it == alias) foldedTarget else it.absoluteFile.normalize()
            }, requireParent = {
                if (it == rawParent) throw failure
                requireHostParent(it)
            }, finalLink = {
                inspected += it
                if (it == alias) "missing/../target" else null
            })
        }.exceptionOrNull())
        assertTrue(canonicalized.isEmpty())
        assertEquals(listOf(alias), inspected)
        assertEquals("original", foldedTarget.readText())
    }

    private fun requireHostParent(parent: File) {
        check(parent.isDirectory) { "Missing host test parent" }
    }
}
