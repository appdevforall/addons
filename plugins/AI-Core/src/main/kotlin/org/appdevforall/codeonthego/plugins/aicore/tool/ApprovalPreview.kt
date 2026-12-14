package org.appdevforall.codeonthego.plugins.aicore.tool

/**
 * How the approval dialog shows a pending call's arguments, declared by the tool's handler so the
 * dialog never matches tool names.
 */
enum class ApprovalPreview {
    /** The arguments as JSON, each value cut short. */
    ARGS,

    /** A diff-style before/after of one edit. */
    EDIT,

    /** The whole shell command, uncut, under the directory it runs in. */
    SHELL_COMMAND,

    /** The command a stop would interrupt, and the Terminal session it runs in. */
    STOP_COMMAND,
}
