package org.appdevforall.codeonthego.plugins.aicore.fragments

import android.content.res.Resources
import org.appdevforall.codeonthego.plugins.aicore.R
import org.appdevforall.codeonthego.plugins.aicore.tool.ApprovalPreview
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [ApprovalPresentation]: the dialog picks its presentation from the preview the
 * handler declares, never from the tool's name, and its message always carries that name whole.
 */
class ApprovalPresentationTest {

    @Test
    fun givenEachPreview_whenItsLabelIsPicked_thenTheMatchingHeadingComesBack() {
        assertEquals(R.string.approval_proposed_change, ApprovalPresentation.argsLabel(ApprovalPreview.EDIT))
        assertEquals(R.string.approval_command, ApprovalPresentation.argsLabel(ApprovalPreview.SHELL_COMMAND))
        assertEquals(R.string.approval_command_to_stop, ApprovalPresentation.argsLabel(ApprovalPreview.STOP_COMMAND))
        assertEquals(R.string.approval_args, ApprovalPresentation.argsLabel(ApprovalPreview.ARGS))
    }

    @Test
    fun givenEverySavedPreviewName_whenRestored_thenTheSamePreviewComesBack() {
        ApprovalPreview.entries.forEach { preview ->
            assertEquals(preview, ApprovalPresentation.named(preview.name))
        }
    }

    /** Words each string as its tag plus its arguments, so a test reads which line is which without copying the English. */
    private val resources = mockk<Resources> {
        val tags = mapOf(
            R.string.approval_tool to "TOOL",
            R.string.approval_source to "FROM",
            R.string.approval_provider_name to "CALLED",
            R.string.approval_read_only_claim to "READ_ONLY",
            R.string.approval_args to "ARGS",
            R.string.approval_proposed_change to "PROPOSED",
        )
        every { getString(any()) } answers { tags.getValue(firstArg()) }
        every { getString(any(), *anyVararg()) } answers {
            val words = args.drop(1).flatMap { (it as? Array<*>)?.toList() ?: listOf(it) }
            (listOf(tags.getValue(firstArg())) + words).joinToString(" ")
        }
    }

    // F222: at font scale 2.0 the title "⚠️ Confirm: <name>" showed "db_devchec_list_…". The stock title is one
    // line, two at most, so the name moved to the message, which scrolls and is never cut short.
    @Test
    fun givenASixtyCharacterToolName_whenTheMessageIsBuilt_thenItOpensWithTheWholeName() {
        val name = "db_devcheck_list_tables_with_their_columns_and_indexes_" + "x".repeat(5)
        assertEquals(60, name.length)

        val message = ApprovalPresentation.message(name, "SQLite debugger", null, false, "Lists them.", ApprovalPreview.ARGS, "{}", resources)

        assertEquals("TOOL $name", message.lines().first())
    }

    @Test
    fun givenAContributedReadOnlyTool_whenTheMessageIsBuilt_thenTheNameAndItsProvenanceFormOneBlockAboveTheRest() {
        val message = ApprovalPresentation.message(
            toolName = "mcp_list_tables",
            source = "MCP servers",
            providerName = "list_tables",
            readOnlyClaim = true,
            description = "Lists the tables.",
            preview = ApprovalPreview.ARGS,
            argsText = "db: app.db",
            resources = resources,
        )

        assertEquals(
            "TOOL mcp_list_tables\nFROM MCP servers\nCALLED list_tables\nREAD_ONLY\n\nLists the tables.\n\nARGS\ndb: app.db",
            message,
        )
    }

    @Test
    fun givenABuiltInEdit_whenTheMessageIsBuilt_thenTheNameStandsAloneAboveTheChange() {
        // No source, so no provider name either, even when one is passed.
        val message = ApprovalPresentation.message(
            "edit_file", null, "edit_file_alias", false, "Edits a file.", ApprovalPreview.EDIT, "- a\n+ b", resources,
        )

        assertEquals("TOOL edit_file\n\nEdits a file.\n\nPROPOSED\n- a\n+ b", message)
    }

    @Test
    fun givenAMissingOrUnknownName_whenRestored_thenItFallsBackToArgs() {
        assertEquals(ApprovalPreview.ARGS, ApprovalPresentation.named(null))
        assertEquals(ApprovalPreview.ARGS, ApprovalPresentation.named("is_edit"))
    }

    // The phone at font_scale 2.0 (1440x3088): dialog 2270 px, title 377, buttons min 183 / full 549.
    // The layout offers the message 2270 - 377 - 183 = 1710.
    @Test
    fun givenThePhoneAtDoubleFontScale_whenTheMessageIsBounded_thenTheButtonsGetTheirFullHeight() {
        val cap = ApprovalPresentation.messageMaxHeightPx(3088, 1710, 549, 183, 288)
        assertEquals(1344, cap)
        assertEquals(2270, 377 + cap + 549)
    }

    @Test
    fun givenAModestFontScale_whenTheMessageIsBounded_thenOnlyTheExtraButtonHeightIsReserved() {
        // Roughly 1.3: dialog 2400, title 200, buttons min 120 / full 330 -> offered 2080.
        assertEquals(1200, ApprovalPresentation.messageMaxHeightPx(2400, 2080, 330, 120, 288)) // half window
        // A short window where the adaptive limit is the tighter one: 1200 - 200 - 330 = 670.
        assertEquals(670, ApprovalPresentation.messageMaxHeightPx(2400, 880, 330, 120, 288))
    }

    @Test
    fun givenSingleRowButtons_whenTheMessageIsBounded_thenNothingIsReserved() {
        assertEquals(1000, ApprovalPresentation.messageMaxHeightPx(2400, 1000, 120, 120, 288))
    }

    @Test
    fun givenNothingFits_whenTheMessageIsBounded_thenTheFloorWins() {
        assertEquals(288, ApprovalPresentation.messageMaxHeightPx(1000, 300, 549, 183, 288))
    }

    @Test
    fun givenNoButtonPanel_whenTheMessageIsBounded_thenItFallsBackToHalfTheWindow() {
        assertEquals(1200, ApprovalPresentation.messageMaxHeightPx(2400, 1710, null, 0, 288))
        assertEquals(0, ApprovalPresentation.messageMaxHeightPx(0, 0, null, 0, 288))
        assertEquals(0, ApprovalPresentation.messageMaxHeightPx(-5, 0, null, 0, 288))
    }

    /** What [simulate] leaves on screen: the message's height and the button panel's. */
    private data class Laid(val message: Int, val buttons: Int)

    /** The message view's `firstOffered`, carried from one [simulate] to the next as the view carries it. */
    private var firstOffered: Int? = null

    /**
     * Replays AppCompat 1.6.1 `AlertDialogLayout.tryOnMeasure`: title, buttons at their minimum, the message
     * at `AT_MOST(H - used)`, the leftover to the buttons, then any height still left to the message in a
     * second measure of it. [natural] is the message's own height; the window is 3088 px tall. Each call is
     * one measure pass; [afterLayout] says a layout ended the previous one, which clears [firstOffered].
     */
    private fun simulate(natural: Int, dialog: Int, title: Int, min: Int, full: Int, afterLayout: Boolean = true): Laid {
        if (afterLayout) firstOffered = null
        // As BoundedScrollView.onMeasure does it.
        fun cap(offered: Int): Int {
            firstOffered = ApprovalPresentation.sequenceFirstOfferPx(firstOffered, offered)
            return ApprovalPresentation.messageMaxHeightPx(3088, offered, full, min, 288, firstOffered)
        }

        val offered1 = dialog - title - min
        var message = minOf(natural, cap(offered1), offered1)
        var remaining = dialog - title - min - message
        val give = minOf(remaining, full - min).coerceAtLeast(0)
        remaining -= give
        if (remaining > 0) {
            val offered2 = message + remaining
            message = minOf(natural, cap(offered2), offered2)
        }
        return Laid(message, min + give)
    }

    // The phone: dialog 2270, title 377, buttons min 183 / full 549.
    @Test
    fun givenAMessageThatFitsWhole_whenTheLayoutMeasuresTwice_thenItIsShownWholeWithFullButtons() {
        assertEquals(Laid(600, 549), simulate(600, 2270, 377, 183, 549))
        assertEquals(Laid(1200, 549), simulate(1200, 2270, 377, 183, 549))
        assertEquals(Laid(1344, 549), simulate(1344, 2270, 377, 183, 549))
    }

    @Test
    fun givenAMessageTallerThanTheRoom_whenTheLayoutMeasures_thenItIsCappedAndTheButtonsKeepTheirHeight() {
        assertEquals(Laid(1344, 549), simulate(2000, 2270, 377, 183, 549))
    }

    @Test
    fun givenTheSecondMeasure_whenTheButtonsAreAlreadyCounted_thenNothingMoreIsReserved() {
        // First offer 1710 -> a later offer of 1344 or less has the 366 px the buttons took counted.
        assertEquals(1344, ApprovalPresentation.messageMaxHeightPx(3088, 1344, 549, 183, 288, 1710))
        assertEquals(1000, ApprovalPresentation.messageMaxHeightPx(3088, 1000, 549, 183, 288, 1710))
        // A fresh sequence offering more than that reserves again.
        assertEquals(1344, ApprovalPresentation.messageMaxHeightPx(3088, 1710, 549, 183, 288, null))
    }

    // ViewRootImpl.measureHierarchy can measure the dialog again at a greater width before its first layout.
    // There the title takes a line fewer (377 -> 300 px), so that pass first offers 1787 px, more than the
    // stale 1710; its second measure (1421) must not reserve the buttons' 366 px again.
    @Test
    fun givenASecondMeasurePassBeforeAnyLayout_whenItOffersMore_thenTheButtonsAreReservedOnlyOnce() {
        val fresh = simulate(1200, 2270, 300, 183, 549)
        assertEquals(Laid(1200, 549), fresh)
        assertEquals(Laid(1200, 549), simulate(1200, 2270, 377, 183, 549))
        assertEquals(fresh, simulate(1200, 2270, 300, 183, 549, afterLayout = false))
    }

    @Test
    fun givenAStoredFirstOffer_whenALaterOfferExceedsIt_thenANewSequenceStarts() {
        assertEquals(1710, ApprovalPresentation.sequenceFirstOfferPx(null, 1710))
        assertEquals(1710, ApprovalPresentation.sequenceFirstOfferPx(1710, 1344))
        assertEquals(1710, ApprovalPresentation.sequenceFirstOfferPx(1710, 1710))
        assertEquals(1787, ApprovalPresentation.sequenceFirstOfferPx(1710, 1787))
    }

    @Test
    fun givenAnUnlimitedOffer_whenTheMessageIsBounded_thenTheWindowCapApplies() {
        assertEquals(1544, ApprovalPresentation.messageMaxHeightPx(3088, Int.MAX_VALUE, 549, 183, 288))
        assertEquals(1544, ApprovalPresentation.messageMaxHeightPx(3088, Int.MAX_VALUE, null, 0, 288))
    }
}
