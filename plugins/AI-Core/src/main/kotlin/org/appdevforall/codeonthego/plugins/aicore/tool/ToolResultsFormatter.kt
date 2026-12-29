package org.appdevforall.codeonthego.plugins.aicore.tool

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult

/** Words a tool batch's results, one body per call, to carry them back to the model. */
fun interface ToolResultsFormatter {

    /**
     * @param calls the tool calls that ran.
     * @param results their results, positionally aligned with [calls].
     * @return one body per result, in order; joined by blank lines they are the batch's user turn.
     */
    suspend fun format(calls: List<ToolCall>, results: List<ToolResult>): List<String>
}
