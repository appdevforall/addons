package org.appdevforall.keymapeditor.model

import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapContext
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeymapModelTest {
    private val editor = setOf(KeymapContext.EDITOR)
    private val save = KeymapBinding("ctrl+s", "ide.editor.files.saveAll", contexts = editor)
    private val find = KeymapBinding("ctrl+f", "ide.editor.find.inFile", contexts = editor)
    private val newProject = KeymapBinding("ctrl+n", "ide.main.createProject", contexts = setOf(KeymapContext.MAIN))
    private val defaults = listOf(save, find, newProject)
    private val targets =
        listOf(
            KeymapTarget("ide.editor.files.saveAll", "Save all", KeymapTarget.Kind.ACTION, emptyList()),
            KeymapTarget("ide.command.dismiss", "", KeymapTarget.Kind.COMMAND, emptyList()),
        )

    private fun model(vararg entries: KeymapUserEntry) = KeymapModel(targets, defaults, entries.toList())

    private fun KeymapModel.row(id: String) = rows().single { it.id == id }

    @Test
    fun keyNotationIsCanonicalAndDisplayed() {
        val key = KeyNotation.parse(" Shift+CTRL+dpad_up ")!!

        assertEquals("ctrl+shift+dpad_up", key.canonical)
        assertEquals("Ctrl+Shift+Dpad Up", key.display)
    }

    @Test
    fun keyNotationRejectsWhatIsNotOneKeystroke() {
        listOf("", "ctrl+", "ctrl", "ctrl+k ctrl+s", "hyper+e", "ctrl++e").forEach { assertNull(it, KeyNotation.parse(it)) }
    }

    @Test
    fun rowsCoverTargetsAndBoundIdsGroupedAndTitled() {
        val rows = model(KeymapUserEntry.Add(KeymapBinding("alt+p", "plugin.action"))).rows()

        assertEquals(
            listOf("ide.editor.find.inFile", "ide.editor.files.saveAll", "ide.main.createProject", "ide.command.dismiss", "plugin.action"),
            rows.map { it.id },
        )
        assertEquals("Save all", rows.single { it.id == "ide.editor.files.saveAll" }.title)
        assertEquals("ide.command.dismiss", rows.single { it.id == "ide.command.dismiss" }.title)
        assertEquals(TargetGroup.OTHER, rows.last().group)
    }

    @Test
    fun removingADefaultAddsARemovalThatHidesIt() {
        val model = model()
        val entries = model.entriesWithout(ShownBinding(save, BindingSource.DEFAULT))

        assertEquals(listOf(KeymapUserEntry.Remove("ctrl+s", "ide.editor.files.saveAll")), entries)
        val updated = KeymapModel(targets, defaults, entries)
        assertTrue(updated.row("ide.editor.files.saveAll").bindings.isEmpty())
        assertTrue(updated.row("ide.editor.files.saveAll").isCustomized)
    }

    @Test
    fun removalMatchesTheKeyInAnyCase() {
        val model = model(KeymapUserEntry.Remove("CTRL+S", "ide.editor.files.saveAll"))

        assertTrue(model.row("ide.editor.files.saveAll").bindings.isEmpty())
    }

    @Test
    fun removalLimitedToOtherContextsKeepsTheDefault() {
        val model = model(KeymapUserEntry.Remove("ctrl+s", "ide.editor.files.saveAll", setOf(KeymapContext.MAIN)))

        assertEquals(listOf(ShownBinding(save, BindingSource.DEFAULT)), model.row("ide.editor.files.saveAll").bindings)
    }

    @Test
    fun changingADefaultRemovesItAndAddsTheNewKey() {
        val changed = save.copy(key = "ctrl+alt+s")

        val entries = model().entriesWith(ShownBinding(save, BindingSource.DEFAULT), changed)

        assertEquals(
            listOf(KeymapUserEntry.Remove("ctrl+s", "ide.editor.files.saveAll"), KeymapUserEntry.Add(changed)),
            entries,
        )
        val bindings = KeymapModel(targets, defaults, entries).row("ide.editor.files.saveAll").bindings
        assertEquals(listOf(ShownBinding(changed, BindingSource.USER)), bindings)
    }

    @Test
    fun changingAUserBindingReplacesItInPlace() {
        val first = KeymapBinding("alt+1", "a")
        val second = KeymapBinding("alt+2", "b")
        val model = model(KeymapUserEntry.Add(first), KeymapUserEntry.Add(second))

        val entries = model.entriesWith(ShownBinding(first, BindingSource.USER), first.copy(key = "alt+9"))

        assertEquals(listOf(KeymapUserEntry.Add(first.copy(key = "alt+9")), KeymapUserEntry.Add(second)), entries)
    }

    @Test
    fun addingAppendsAndRemovingAUserBindingDeletesIt() {
        val added = KeymapBinding("alt+1", "ide.editor.files.saveAll")
        val model = KeymapModel(targets, defaults, model().entriesWith(null, added))

        assertEquals(listOf(KeymapUserEntry.Add(added)), model.userEntries)
        assertEquals(emptyList<KeymapUserEntry>(), model.entriesWithout(ShownBinding(added, BindingSource.USER)))
    }

    @Test
    fun resetDropsOnlyThatTargetsEntries() {
        val other = KeymapUserEntry.Add(KeymapBinding("alt+1", "a"))
        val model =
            model(
                KeymapUserEntry.Remove("ctrl+s", "ide.editor.files.saveAll"),
                other,
                KeymapUserEntry.Add(KeymapBinding("alt+s", "ide.editor.files.saveAll")),
            )

        assertEquals(listOf(other), model.entriesResetting("ide.editor.files.saveAll"))
        assertFalse(KeymapModel(targets, defaults, listOf(other)).row("ide.editor.files.saveAll").isCustomized)
    }

    @Test
    fun conflictsShareAKeyAndAContext() {
        val model = model()

        assertEquals(
            listOf(ShownBinding(find, BindingSource.DEFAULT)),
            model.conflictsWith(KeymapBinding("CTRL+F", "x", contexts = editor), null),
        )
        assertTrue(model.conflictsWith(KeymapBinding("ctrl+n", "x", contexts = editor), null).isEmpty())
        assertEquals(1, model.conflictsWith(KeymapBinding("ctrl+n", "x", contexts = setOf(KeymapContext.GLOBAL)), null).size)
    }

    @Test
    fun theBindingBeingEditedIsNotItsOwnConflict() {
        val shown = ShownBinding(save, BindingSource.DEFAULT)

        assertTrue(model().conflictsWith(save, shown).isEmpty())
    }
}
