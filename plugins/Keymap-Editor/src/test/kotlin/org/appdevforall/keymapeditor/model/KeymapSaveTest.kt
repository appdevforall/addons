package org.appdevforall.keymapeditor.model

import org.appdevforall.codeonthego.plugins.services.IdeKeymapService
import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapIssue
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.appdevforall.codeonthego.plugins.services.KeymapWriteResult
import org.appdevforall.codeonthego.plugins.services.UserKeymap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeymapSaveTest {
    private class FakeService(
        var file: UserKeymap,
    ) : IdeKeymapService {
        var writes = 0

        override fun getBindableTargets(): List<KeymapTarget> = emptyList()

        override fun getDefaultBindings(): List<KeymapBinding> = emptyList()

        override fun getUserKeymap(): UserKeymap = file

        override fun writeUserEntries(entries: List<KeymapUserEntry>): KeymapWriteResult {
            writes++
            file = UserKeymap(entries, emptyList())
            return KeymapWriteResult(true, emptyList())
        }
    }

    private val old = KeymapUserEntry.Add(KeymapBinding("ctrl+s", "ide.command.save"))
    private val new = KeymapUserEntry.Remove("ctrl+f", "ide.editor.find")

    @Test
    fun aFileRejectedAsAWholeIsNeverOverwritten() {
        val problem = KeymapIssue(null, "keymap file is not valid JSON")
        val broken = UserKeymap(emptyList(), listOf(problem))
        val service = FakeService(broken)

        assertEquals(SaveOutcome.Rejected(listOf(problem)), service.saveIfUnchanged(broken, listOf(new)))
        assertEquals(0, service.writes)
        assertEquals(broken, service.file)
    }

    @Test
    fun aFileWithOnlyBadEntriesCanStillBeSaved() {
        val loaded = UserKeymap(listOf(old), listOf(KeymapIssue(1, "entry has no \"key\"")))
        val service = FakeService(loaded)

        assertNull(loaded.fileProblem)
        assertEquals(SaveOutcome.Saved(UserKeymap(listOf(old, new), emptyList())), service.saveIfUnchanged(loaded, listOf(old, new)))
        assertEquals(1, service.writes)
    }

    @Test
    fun anOutsideEditIsNotOverwritten() {
        val edited = UserKeymap(listOf(old), emptyList())
        val service = FakeService(edited)

        assertEquals(SaveOutcome.Stale(edited), service.saveIfUnchanged(UserKeymap(emptyList(), emptyList()), listOf(new)))
        assertEquals(0, service.writes)
    }
}
