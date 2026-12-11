package com.itsaky.androidide.plugins.aicore.tool

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit tests for [LookFirst]: a blind write becomes a read of its file, once per file. */
class LookFirstTest {

    private val edit = mockk<ToolHandler>(relaxed = true, moreInterfaces = arrayOf(ShowsFileFirst::class)).also {
        every { it.trackedPathArgs } returns listOf("file_path")
        coEvery { (it as ShowsFileFirst).fileToShowFirst(any()) } answers { firstArg<Map<String, Any?>>()["needs"] as String? }
    }
    private val read = mockk<ToolHandler>(relaxed = true).also { every { it.trackedPathArgs } returns listOf("file_path") }
    private val lookFirst = LookFirst({ name -> mapOf("edit_file" to edit, "read_file" to read)[name] })

    private fun editOf(needs: String?, path: String? = needs) =
        ToolCall("edit_file", mapOf("needs" to needs, "file_path" to path))

    @Test
    fun givenAFileTheRunHasRead_whenAWriteToItMisses_thenTheWriteRunsAndFailsAsItIs() = runTest {
        // Reading it again would be the call the run has just made, which the loop stops as a repeat.
        lookFirst.insteadOf(ToolCall("read_file", mapOf("file_path" to "Main.kt")))

        assertNull(lookFirst.insteadOf(editOf("app/src/Main.kt")))
    }

    @Test
    fun givenAFileTheRunHasWritten_whenALaterWriteToItMisses_thenTheWriteRunsAndFailsAsItIs() = runTest {
        lookFirst.insteadOf(editOf(needs = null, path = "app/src/Main.kt"))

        assertNull(lookFirst.insteadOf(editOf("app/src/Main.kt")))
    }

    @Test
    fun givenAWriteThatNeedsItsFileSeen_whenAsked_thenAReadOfThatFileRunsInstead() = runTest {
        assertEquals(ToolCall("read_file", mapOf("file_path" to "app/Main.kt")), lookFirst.insteadOf(editOf("app/Main.kt")))
    }

    @Test
    fun givenAFileAlreadyShown_whenAWriteToItMissesAgain_thenTheWriteRunsAndFailsAsItIs() = runTest {
        // Shown the file once, a model that still misses needs the error, not the file again.
        lookFirst.insteadOf(editOf("app/Main.kt"))

        assertNull(lookFirst.insteadOf(editOf("app/Main.kt")))
        assertEquals("app/Other.kt", lookFirst.insteadOf(editOf("app/Other.kt"))?.args?.get("file_path"))
    }

    @Test
    fun givenAWriteThatCanGoAhead_whenAsked_thenItRunsAsSent() = runTest {
        assertNull(lookFirst.insteadOf(editOf(null)))
    }

    @Test
    fun givenAToolThatWritesNoFile_whenAsked_thenItRunsAsSent() = runTest {
        assertNull(lookFirst.insteadOf(ToolCall("list_files", emptyMap())))
    }
}
