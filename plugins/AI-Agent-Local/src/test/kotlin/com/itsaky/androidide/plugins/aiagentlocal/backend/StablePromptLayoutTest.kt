package com.itsaky.androidide.plugins.aiagentlocal.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StablePromptLayoutTest {

    private val layout = StablePromptLayout()

    private fun system(minute: String, folder: String = "app/src/main/java/com/example") = """
        You are a coding assistant.

        Current date and time on the user's device: Friday, 11 December 2026, $minute
        - New classes go in: $folder
    """.trimIndent()

    private fun user(text: String) = PromptTurn("user", text)

    private fun assistant(text: String) = PromptTurn("assistant", text)

    /** The text the engine is given, up to where the model's reply begins. */
    private fun PromptLayout.rendered() =
        (listOfNotNull(system) + turns.map { "${it.role}: ${it.content}" }).joinToString("\n")

    @Test
    fun givenTheFirstRequestOfAConversation_whenArranged_thenNothingIsChanged() {
        val turns = listOf(user("Read MainActivity.java"))

        assertEquals(PromptLayout(system("08:55"), turns), layout.arrange(system("08:55"), turns))
    }

    @Test
    fun givenTheMinuteChanged_whenTheNextTurnIsArranged_thenTheSystemPromptStaysAndThatTurnCarriesTheNewLine() {
        val first = listOf(user("Read MainActivity.java"))
        layout.arrange(system("08:55"), first)

        val arranged = layout.arrange(system("08:57"), first + assistant("Done.") + user("Add a method"))

        assertEquals(system("08:55"), arranged.system)
        assertEquals(first + assistant("Done."), arranged.turns.dropLast(1))
        assertEquals(
            StablePromptLayout.UPDATE_HEADING +
                "\nCurrent date and time on the user's device: Friday, 11 December 2026, 08:57" +
                "\n\nAdd a method",
            arranged.turns.last().content,
        )
    }

    @Test
    fun givenTheSystemPromptKeepsChanging_whenEachTurnIsArranged_thenEveryPromptStartsWithTheOneBefore() {
        // What lets the engine keep everything it has read: only an appended prompt is free.
        var turns = listOf(user("one"))
        var previous = layout.arrange(system("08:55"), turns).rendered()

        for ((minute, question) in listOf("08:57" to "two", "08:57" to "three", "09:02" to "four")) {
            turns = turns + assistant("reply") + user(question)
            val next = layout.arrange(system(minute), turns).rendered()

            assertTrue("\n$next\ndoes not start with\n$previous", next.startsWith(previous))
            previous = next
        }
    }

    @Test
    fun givenAnUnchangedSystemPrompt_whenArranged_thenNoTurnIsTouched() {
        val first = listOf(user("one"))
        layout.arrange(system("08:55"), first)
        val turns = first + assistant("reply") + user("two")

        assertEquals(PromptLayout(system("08:55"), turns), layout.arrange(system("08:55"), turns))
    }

    @Test
    fun givenALineChangedAndThenChangedBack_whenArranged_thenTheModelIsToldTheFirstValueAgain() {
        // The pinned prompt still says the first value, but the turn after it said otherwise.
        var turns = listOf(user("one"))
        layout.arrange(system("08:55", folder = "a"), turns)
        turns = turns + assistant("reply") + user("two")
        layout.arrange(system("08:55", folder = "b"), turns)
        turns = turns + assistant("reply") + user("three")

        val arranged = layout.arrange(system("08:55", folder = "a"), turns)

        assertEquals(
            StablePromptLayout.UPDATE_HEADING + "\n- New classes go in: a\n\nthree",
            arranged.turns.last().content,
        )
    }

    @Test
    fun givenASystemPromptThatGainedALine_whenArranged_thenItReplacesTheOneTheConversationStartedWith() {
        // Which old line a new one stands for cannot be told, so the model gets the prompt as it is.
        val first = listOf(user("one"))
        layout.arrange(system("08:55"), first)
        val longer = system("08:55") + "\n- Layouts go in: app/src/main/res/layout"
        val turns = first + assistant("reply") + user("two")

        assertEquals(PromptLayout(longer, turns), layout.arrange(longer, turns))
    }

    @Test
    fun givenAnotherConversation_whenArranged_thenTheSystemPromptStaysAndItsFirstTurnCarriesTheNewLine() {
        // The engine has read the instructions of the conversation before; only an unchanged
        // system prompt lets it keep them for this one.
        layout.arrange(system("08:55"), listOf(user("one")))

        val arranged = layout.arrange(system("09:30"), listOf(user("something else")))

        assertEquals(system("08:55"), arranged.system)
        assertEquals(
            StablePromptLayout.UPDATE_HEADING +
                "\nCurrent date and time on the user's device: Friday, 11 December 2026, 09:30" +
                "\n\nsomething else",
            arranged.turns.single().content,
        )
    }

    @Test
    fun givenAnotherConversationAfterALineChanged_whenArranged_thenItIsToldEveryLineThatDiffersFromTheStart() {
        // The turn that told the model about folder "b" is gone with the conversation it was in.
        val first = listOf(user("one"))
        layout.arrange(system("08:55", folder = "a"), first)
        layout.arrange(system("08:55", folder = "b"), first + assistant("reply") + user("two"))

        val arranged = layout.arrange(system("08:55", folder = "b"), listOf(user("something else")))

        assertEquals(system("08:55", folder = "a"), arranged.system)
        assertEquals(
            StablePromptLayout.UPDATE_HEADING + "\n- New classes go in: b\n\nsomething else",
            arranged.turns.single().content,
        )
    }

    @Test
    fun givenAnotherConversationWithMostlyOtherInstructions_whenArranged_thenItGetsItsOwnSystemPrompt() {
        // Telling the model nearly every line again would cost more than reading the prompt.
        layout.arrange(system("08:55"), listOf(user("one")))
        val other = "You review pull requests.\n\nToday is Saturday.\n- Be brief."
        val turns = listOf(user("something else"))

        assertEquals(PromptLayout(other, turns), layout.arrange(other, turns))
    }

    @Test
    fun givenTheLastTurnIsSentAgain_whenArranged_thenItKeepsTheLineItCarried() {
        // A retry must not move the update to nowhere: the pinned prompt still holds the old line.
        val first = listOf(user("one"))
        layout.arrange(system("08:55"), first)
        val turns = first + assistant("reply") + user("two")
        val sent = layout.arrange(system("08:57"), turns)

        assertEquals(sent, layout.arrange(system("08:57"), turns))
    }
}
