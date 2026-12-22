package com.appdevforall.python.plugin

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The order of Run app and Run current file taps, so the newest tap for a run wins, whichever action made it.
 *
 * A tap is numbered as it happens, on the main thread, before any file lookup. Only once a lookup finishes is it
 * known which run it replaces (its slot: Run current file on Run app's entry point uses Run app's run), and lookups
 * can finish out of order. A tap therefore runs only if no newer tap has been queued on the same slot.
 */
internal class RunTaps {
    private val count = AtomicLong()
    private val newest = ConcurrentHashMap<String, Long>()

    /** Numbers a tap. Call it when the tap happens, before any lookup. */
    fun tap(): Long = count.incrementAndGet()

    /** Records that [tap] will replace [slot]'s run. An older tap queued after a newer one changes nothing. */
    fun queue(slot: String, tap: Long) {
        newest.merge(slot, tap, ::maxOf)
    }

    /** Whether [tap] is the newest tap queued on [slot], so it may run. */
    fun isNewest(slot: String, tap: Long): Boolean = newest[slot] == tap

    companion object {
        /**
         * The run a Run current file tap on [file] replaces. The file Run app runs as itself, its [entry] point such as a
         * Flask app.py, shares Run app's run: a second copy would fail on the port the first still holds. manage.py does
         * not qualify: Run app runs it with runserver, but Run current file runs it bare, with no port.
         */
        fun currentFileSlot(file: File, entry: File?): String =
            if (entry != null && entry.name != "manage.py" && entry.absoluteFile.normalize() == file.absoluteFile.normalize()) {
                PythonToolsPlugin.ACTION_RUN_APP
            } else {
                PythonToolsPlugin.ACTION_RUN_CURRENT_FILE
            }
    }
}
