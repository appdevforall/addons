package org.appdevforall.keymapeditor.model

import org.appdevforall.codeonthego.plugins.services.IdeKeymapService
import org.appdevforall.codeonthego.plugins.services.KeymapIssue
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.appdevforall.codeonthego.plugins.services.UserKeymap

/** Why the IDE rejected the user's file as a whole, or null when it could read the file. */
val UserKeymap.fileProblem: KeymapIssue?
    get() = problems.firstOrNull { it.entryIndex == null }

/** The outcome of [saveIfUnchanged]. */
sealed interface SaveOutcome {
    /** Written; [keymap] is the file as reloaded. */
    data class Saved(
        val keymap: UserKeymap,
    ) : SaveOutcome

    /** Written, but reading the file back failed with [error], so what it holds now is unknown. */
    data class SavedNotReloaded(
        val error: Exception,
    ) : SaveOutcome

    /** Not written, because the file now holds [keymap] rather than what the change was based on. */
    data class Stale(
        val keymap: UserKeymap,
    ) : SaveOutcome

    /** Not saved, because of [problems]. */
    data class Rejected(
        val problems: List<KeymapIssue>,
    ) : SaveOutcome
}

/**
 * Replaces the user's entries with [entries], a change based on [expected]. Writes nothing when
 * the file no longer matches [expected], since that would overwrite an outside edit, or when it
 * has a [fileProblem]: its entries are then unknown, and writing would erase them all.
 */
fun IdeKeymapService.saveIfUnchanged(
    expected: UserKeymap?,
    entries: List<KeymapUserEntry>,
): SaveOutcome {
    val current = getUserKeymap()
    if (current != expected) return SaveOutcome.Stale(current)
    current.fileProblem?.let { return SaveOutcome.Rejected(listOf(it)) }
    val written = writeUserEntries(entries)
    if (!written.saved) return SaveOutcome.Rejected(written.problems)
    return try {
        SaveOutcome.Saved(getUserKeymap())
    } catch (e: Exception) {
        SaveOutcome.SavedNotReloaded(e)
    }
}
