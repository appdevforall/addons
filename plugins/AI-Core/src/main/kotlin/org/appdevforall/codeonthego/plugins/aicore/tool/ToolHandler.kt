package org.appdevforall.codeonthego.plugins.aicore.tool

import org.appdevforall.codeonthego.plugins.aicore.models.ToolResult

/**
 * Interface for handling tool execution.
 */
interface ToolHandler {
    /**
     * The unique name of this tool.
     */
    val toolName: String

    /**
     * What this tool does, for a contributed tool, which brings its own. Empty for a built-in: its
     * wording, arguments included, is `tool_descriptions.yml`'s; see `ToolDescriptions`. A built-in
     * that sets it has it added after that wording, for what only the code knows.
     */
    val description: String
        get() = ""

    /**
     * Execute the tool with the given arguments.
     *
     * @param args Map of argument names to values
     * @return ToolResult indicating success or failure
     */
    suspend fun execute(args: Map<String, Any?>): ToolResult

    /**
     * Whether this tool requires user approval before execution.
     */
    val requiresApproval: Boolean
        get() = false

    /**
     * Whether this tool rewrites project files, which is what the progress guard reads. Declared by
     * the handlers that write; needing approval is not the same thing, as a build tool asks first
     * without changing a file.
     */
    val mutatesProject: Boolean
        get() = false

    /**
     * Whether this tool writes a file's content, which is what tells a run whether a change it set out
     * to make was made. Narrower than [mutatesProject]: a shell command or a dependency change also
     * changes the project, but its failure is not a failed file change, nor its success a redone one.
     */
    val writesFiles: Boolean
        get() = false

    /**
     * Whether this tool takes a path naming no file for the one project file of that name, as
     * `edit_file` does. A failed write is keyed the same way (see `PathGuard.writeKeyOf`), so a
     * tool that writes exactly the path it was given is not matched to another file of that name.
     */
    val correctsPaths: Boolean
        get() = false

    /**
     * JSON Schema for the arguments, in the shape the backend's tool definitions take. Empty means
     * untyped, flat string arguments, which is what the tool-call protocol supports today.
     */
    val parametersSchema: Map<String, Any>
        get() = emptyMap()

    /**
     * The tool's name as a person should read it, for the approval dialog and anywhere else a tool
     * is named on screen. Defaults to the registered name, which is what a built-in wants.
     */
    val displayName: String
        get() = toolName

    /**
     * Where this tool came from, shown next to [displayName] so consent is informed: approving a
     * tool that reaches a remote server is a different decision from approving a local edit. Null
     * for the agent's own tools, which need no provenance.
     */
    val sourceLabel: String?
        get() = null

    /**
     * Whether an "Always Allow" answer may cover this tool for the rest of the session. False for
     * anything running outside the agent's own path containment, where the dialog is the only
     * control there is.
     */
    val allowsSessionApproval: Boolean
        get() = true

    /**
     * Whether [allowsSessionApproval] rests only on the tool's provider saying it only reads, a
     * claim nothing here can check. The approval dialog then says so above "Always Allow". False
     * for a built-in, whose code is this plugin's own.
     */
    val readOnlyOnProvidersWord: Boolean
        get() = false

    /**
     * What an "Always Allow" answer is recorded under, or null for the name the call was made
     * under, which is what a built-in wants: its name never changes hands. A contributed tool
     * overrides it, because its registered name can pass to another plugin's tool when the sources
     * change mid-session, and its provider can republish it under the same name doing something
     * else.
     */
    val sessionApprovalKey: String?
        get() = null

    /** How the approval dialog shows this tool's arguments. */
    val approvalPreview: ApprovalPreview
        get() = ApprovalPreview.ARGS

    /**
     * Arg keys whose values are filesystem paths. The Executor verifies each of
     * these resolves within the project root before the tool runs, so no handler
     * can forget the containment check. Empty by default (non-filesystem tools).
     */
    val pathArgs: List<String>
        get() = emptyList()

    val resolvesPathsInternally: Boolean
        get() = false

    /**
     * The [pathArgs] keys naming what a call reads or writes, for the progress guard. All of them by
     * default; a shell command's working directory is where it runs, not what it touches.
     */
    val trackedPathArgs: List<String>
        get() = pathArgs

    /**
     * Values a [pathArgs] key falls back to when the call omits it, keyed the same way. Declared
     * here so the progress guard sees the file a defaulted write actually touches.
     */
    val pathDefaults: Map<String, String>
        get() = emptyMap()

    /**
     * The argument keys that say what a file write changes, apart from its path: two calls with the
     * same values make the same change. Matters only for a tool whose failures can be
     * [org.appdevforall.codeonthego.plugins.aicore.models.ToolResult.alreadyMade] or
     * [org.appdevforall.codeonthego.plugins.aicore.models.ToolResult.madeIfUnchanged].
     */
    val changeArgs: List<String>
        get() = emptyList()

    /**
     * Alternative argument names, alias → canonical. Small models reliably invent near-miss keys
     * ("old" for "old_string") and the grammar constrains none of them, so the choice is remapping
     * or burning a turn. Applied before the required-argument check; a supplied canonical key wins.
     */
    val argAliases: Map<String, String>
        get() = emptyMap()

    /**
     * Cheap, side-effect-free check run **before** the user is asked to approve the call, so no
     * dialog is spent on an edit that cannot succeed — which wastes the one moment of attention the
     * safety design rests on. Must not mutate: the call may still be denied, and [execute] re-checks.
     * @param args the normalized call arguments.
     * @return acceptance, carrying the arguments to run, or the failure to report instead.
     */
    suspend fun validate(args: Map<String, Any?>): Validation = Validation.Accepted(args)
}

/** Outcome of [ToolHandler.validate]. */
sealed interface Validation {
    /**
     * The call is applicable and should be approved and run.
     * @property args the arguments to actually use; a handler may return a corrected copy, and these
     *   are what the approval dialog shows, so the user reviews what will run.
     */
    data class Accepted(val args: Map<String, Any?>) : Validation

    /** The call cannot succeed; [result] goes back to the model and the user is never prompted. */
    data class Rejected(val result: ToolResult) : Validation
}
