package org.appdevforall.keymapeditor.model

import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapContext
import org.appdevforall.codeonthego.plugins.services.KeymapParameter
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry

/** Where a shown binding comes from. */
enum class BindingSource {
    /** A built-in binding the user has not removed. */
    DEFAULT,

    /** A binding from the user's keymap file. */
    USER,
}

/** A binding in effect, with where it comes from. */
data class ShownBinding(
    val binding: KeymapBinding,
    val source: BindingSource,
)

/** The section a target is listed under, from its ID. */
enum class TargetGroup(
    val title: String,
) {
    EDITOR("Editor"),
    MAIN("Projects screen"),
    COMMANDS("Commands"),
    OTHER("Other and plugins"),
    ;

    companion object {
        fun of(id: String): TargetGroup =
            when {
                id.startsWith("ide.editor.") -> EDITOR
                id.startsWith("ide.main.") -> MAIN
                id.startsWith("ide.command.") -> COMMANDS
                else -> OTHER
            }
    }
}

/**
 * One command or action and the bindings in effect for it.
 *
 * @property isCustomized Whether the user's file holds any entry for it, so it can be reset.
 */
data class TargetRow(
    val id: String,
    val title: String,
    val group: TargetGroup,
    val parameters: List<KeymapParameter>,
    val bindings: List<ShownBinding>,
    val isCustomized: Boolean,
)

/**
 * The keymap as the editor shows it: the defaults with the user's removals applied, plus the
 * user's bindings. Every edit returns the new list of user entries to save; the model itself never
 * changes, so a failed save leaves nothing to roll back.
 *
 * Mirrors the IDE's rule that a removal in the user's file affects only the defaults, and only on
 * the same key and target.
 */
class KeymapModel(
    targets: List<KeymapTarget>,
    private val defaults: List<KeymapBinding>,
    /** The user's entries, in file order. */
    val userEntries: List<KeymapUserEntry>,
) {
    private val targetsById = targets.associateBy { it.id }

    private val userBindings: List<KeymapBinding> =
        userEntries.filterIsInstance<KeymapUserEntry.Add>().map { it.binding }

    /** The defaults still in effect after the user's removals, with their remaining contexts. */
    private val effectiveDefaults: List<KeymapBinding> =
        defaults.mapNotNull { binding ->
            val removals =
                userEntries.filterIsInstance<KeymapUserEntry.Remove>().filter {
                    it.command == binding.command && sameKey(it.key, binding.key)
                }
            val remaining =
                removals.fold(binding.contexts) { contexts, removal -> removal.contexts?.let { contexts - it } ?: emptySet() }
            if (remaining.isEmpty()) null else binding.copy(contexts = remaining)
        }

    /** Every binding in effect: defaults first, then the user's. */
    val shownBindings: List<ShownBinding> =
        effectiveDefaults.map { ShownBinding(it, BindingSource.DEFAULT) } +
            userBindings.map { ShownBinding(it, BindingSource.USER) }

    /**
     * One row per known target and per ID any binding names, sorted by group and then title.
     * A target with no title is shown by its ID.
     */
    fun rows(): List<TargetRow> {
        val customized =
            userEntries
                .map {
                    when (it) {
                        is KeymapUserEntry.Add -> it.binding.command
                        is KeymapUserEntry.Remove -> it.command
                    }
                }.toSet()
        val ids = targetsById.keys + defaults.map { it.command } + userBindings.map { it.command }
        return ids
            .map { id ->
                val target = targetsById[id]
                TargetRow(
                    id = id,
                    title = target?.title?.takeIf { it.isNotBlank() } ?: id,
                    group = TargetGroup.of(id),
                    parameters = target?.parameters.orEmpty(),
                    bindings = shownBindings.filter { it.binding.command == id },
                    isCustomized = id in customized,
                )
            }.sortedWith(compareBy<TargetRow> { it.group }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title })
    }

    /** The user entries after replacing [old] with [new], or adding [new] when [old] is null. */
    fun entriesWith(
        old: ShownBinding?,
        new: KeymapBinding,
    ): List<KeymapUserEntry> =
        when (old?.source) {
            null -> userEntries + KeymapUserEntry.Add(new)
            BindingSource.DEFAULT -> entriesWithout(old) + KeymapUserEntry.Add(new)
            BindingSource.USER -> {
                val index = indexOfUserBinding(old.binding)
                userEntries.toMutableList().apply { set(index, KeymapUserEntry.Add(new)) }
            }
        }

    /** The user entries after removing [shown]: a default is removed by key and target, a user binding is deleted. */
    fun entriesWithout(shown: ShownBinding): List<KeymapUserEntry> =
        when (shown.source) {
            BindingSource.DEFAULT -> userEntries + KeymapUserEntry.Remove(shown.binding.key, shown.binding.command)
            BindingSource.USER -> userEntries.toMutableList().apply { removeAt(indexOfUserBinding(shown.binding)) }
        }

    /** The user entries without any that name [targetId], which restores its defaults. */
    fun entriesResetting(targetId: String): List<KeymapUserEntry> =
        userEntries.filterNot {
            when (it) {
                is KeymapUserEntry.Add -> it.binding.command == targetId
                is KeymapUserEntry.Remove -> it.command == targetId
            }
        }

    /**
     * The bindings in effect that share [binding]'s key in at least one context, other than
     * [editing] itself. Global bindings are counted in every context, since they fire everywhere.
     */
    fun conflictsWith(
        binding: KeymapBinding,
        editing: ShownBinding?,
    ): List<ShownBinding> =
        shownBindings.filter { other ->
            other != editing &&
                sameKey(other.binding.key, binding.key) &&
                overlap(other.binding.contexts, binding.contexts)
        }

    private fun indexOfUserBinding(binding: KeymapBinding): Int {
        val index = userEntries.indexOfFirst { it is KeymapUserEntry.Add && it.binding == binding }
        require(index >= 0) { "binding is not in the user's entries: $binding" }
        return index
    }

    private fun overlap(
        first: Set<KeymapContext>,
        second: Set<KeymapContext>,
    ) = KeymapContext.GLOBAL in first || KeymapContext.GLOBAL in second || first.any { it in second }

    companion object {
        /** Whether two key texts name the same keystroke, however they are spelled. */
        fun sameKey(
            first: String,
            second: String,
        ): Boolean {
            val a = KeyNotation.parse(first)
            val b = KeyNotation.parse(second)
            return if (a != null && b != null) a.canonical == b.canonical else first.trim().equals(second.trim(), ignoreCase = true)
        }
    }
}
