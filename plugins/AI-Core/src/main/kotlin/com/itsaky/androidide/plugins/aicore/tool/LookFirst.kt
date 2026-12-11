package com.itsaky.androidide.plugins.aicore.tool

/**
 * A file-writing tool that can tell, without changing anything, that a call cannot be made as
 * sent because the model has not seen the file it names.
 */
interface ShowsFileFirst {

    /**
     * The file the model has to see before [args] can work: an edit whose text to replace is not
     * in the file exactly once, or a create over a file that exists.
     *
     * @param args the call's arguments.
     * @return that file's project-relative path; null when the call can go ahead, or fails for a
     *   reason reading the file would not fix.
     */
    suspend fun fileToShowFirst(args: Map<String, Any?>): String?
}

/**
 * Turns a write the model sent blind into a read of the file it names, for a file the run has
 * neither read nor written yet. One instance serves one run.
 *
 * A small model edits a file it has not read, guessing the text to replace; told that the guess
 * failed, it sends the same call again. Run as a read instead, the turn puts the file's text in
 * front of the model with the request still to do, which is the order its instructions ask for.
 *
 * @param handlerOf the handler registered for a tool name.
 * @param readTool the tool that reads a file, taking its path as [pathArg].
 * @param pathArg [readTool]'s path argument.
 */
class LookFirst(
    private val handlerOf: (String) -> ToolHandler?,
    private val readTool: String = "read_file",
    private val pathArg: String = "file_path",
) {

    private val seen = mutableSetOf<String>()

    /**
     * The read to run in place of [call].
     *
     * @param call the call the model sent.
     * @return a read of the file [call] needs seen first; null when [call] should run as sent,
     *   which includes a miss on a file the run has already read or written.
     */
    suspend fun insteadOf(call: ToolCall): ToolCall? {
        val handler = handlerOf(call.name) ?: return null
        val file = (handler as? ShowsFileFirst)?.fileToShowFirst(call.args)
        if (file == null) {
            // ponytail: files are told apart by name alone, so a same-named file in another folder
            // counts as seen and its miss is reported instead of read; key by resolved path if
            // that case shows up.
            seen += handler.pathsIn(call.args).map(::nameOf)
            return null
        }
        return if (seen.add(nameOf(file))) ToolCall(readTool, mapOf(pathArg to file)) else null
    }

    private fun nameOf(path: String): String = path.trimEnd('/').substringAfterLast('/')
}
