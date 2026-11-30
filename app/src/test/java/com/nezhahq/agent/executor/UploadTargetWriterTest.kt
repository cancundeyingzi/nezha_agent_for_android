package com.nezhahq.agent.executor

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UploadTargetWriterTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun freshNestedParentIsPreparedBeforeFinalLeafResolution() = runBlocking {
        val source = temporary.newFile().apply { writeText("new") }
        val target = File(temporary.root, "one/two/three/target")
        val parent = checkNotNull(target.parentFile)
        assertFalse(parent.exists())
        replaceFile(source, target, resolveTarget = {
            assertTrue(checkNotNull(it.parentFile).isDirectory)
            it.canonicalFile
        }, preserveAttributes = { _, _ -> })
        assertEquals("new", target.readText())
        assertEquals(listOf(target), parent.listFiles()!!.toList())
    }

    @Test fun partialCopyCannotDamageExistingTarget() = runBlocking {
        val source = temporary.newFile().apply { writeText("new content") }
        val target = temporary.newFile().apply { writeText("original") }
        val failure = runCatching {
            replaceFile(source, target, resolveTarget = File::getCanonicalFile, preserveAttributes = { _, _ -> }, copy = { _, staged ->
                staged.writeText("partial")
                throw IOException("disk full")
            })
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("original", target.readText())
        assertEquals(setOf(source, target), temporary.root.listFiles()!!.toSet())
    }

    @Test fun cancellationDuringCopyPreservesTargetAndDeletesStaging() = runBlocking {
        val source = temporary.newFile().apply { writeText("new") }
        val target = temporary.newFile().apply { writeText("old") }
        val cancelled = CancellationException("cancelled")
        val writer = UploadTargetWriter(NoPrivilegedFileShell) { input, output ->
            replaceFile(input, output, resolveTarget = File::getCanonicalFile, preserveAttributes = { _, _ -> }, copy = { _, staged ->
                staged.writeText("partial")
                throw cancelled
            })
        }
        val failure = runCatching { writer.save(source, target.path) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals("cancelled", failure!!.message)
        assertEquals("old", target.readText())
        assertEquals(setOf(source, target), temporary.root.listFiles()!!.toSet())
    }

    @Test fun failedAttributePreservationOrRenameDoesNotReplaceTarget() = runBlocking {
        val source = temporary.newFile().apply { writeText("new") }
        val target = temporary.newFile().apply { writeText("old") }
        for (failAttributes in listOf(false, true)) {
            val failure = runCatching {
                replaceFile(source, target, rename = { _, _ -> false }, resolveTarget = File::getCanonicalFile, preserveAttributes = { _, _ ->
                    if (failAttributes) throw IOException("metadata denied")
                })
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals("old", target.readText())
            assertEquals(setOf(source, target), temporary.root.listFiles()!!.toSet())
        }
    }

    @Test fun targetIsUntouchedUntilVerifiedStagingAndMetadataAreReady() = runBlocking {
        val source = temporary.newFile().apply { writeText("new") }
        val target = temporary.newFile().apply { writeText("old") }
        var metadataReady = false
        replaceFile(source, target, rename = { stage, destination ->
            assertTrue(metadataReady)
            assertEquals("old", destination.readText())
            assertEquals("new", stage.readText())
            java.nio.file.Files.move(stage.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            true
        }, resolveTarget = File::getCanonicalFile, preserveAttributes = { original, stage ->
            assertEquals(target.canonicalFile, original)
            assertEquals(target.parentFile, stage.parentFile)
            assertEquals("new", stage.readText())
            metadataReady = true
        })
        assertEquals("new", target.readText())
        assertEquals(setOf(source, target), temporary.root.listFiles()!!.toSet())
    }

}
