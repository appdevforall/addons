package com.appdevforall.python.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RunTapsTest {

    private val taps = RunTaps()

    @Test
    fun aLoneTapRuns() {
        val t = taps.tap()
        taps.queue(APP, t)
        assertTrue(taps.isNewest(APP, t))
    }

    @Test
    fun aTapQueuedAfterANewerOneInItsSlotIsNotTheNewest() {
        // As when Run current file on app.py, then Run app, are tapped, and the file's lookup ends after Run app queued.
        val file = taps.tap()
        val app = taps.tap()
        taps.queue(APP, app)
        taps.queue(APP, file)
        assertTrue(taps.isNewest(APP, app))
        assertFalse(taps.isNewest(APP, file))
    }

    @Test
    fun aRunAppTapAfterAnEarlierRunCurrentFileTapOnTheEntryPointWins() {
        val file = taps.tap()
        taps.queue(APP, file)
        val app = taps.tap()
        taps.queue(APP, app)
        assertFalse(taps.isNewest(APP, file))
        assertTrue(taps.isNewest(APP, app))
    }

    @Test
    fun aScriptTapThenRunAppBothRun() {
        // Separate runs: a script can talk to a server that Run app started.
        val script = taps.tap()
        val app = taps.tap()
        taps.queue(APP, app)
        taps.queue(FILE, script)
        assertTrue(taps.isNewest(FILE, script))
        assertTrue(taps.isNewest(APP, app))
    }

    @Test
    fun twoRunCurrentFileTapsWhoseLookupsEndOutOfOrderRunOnlyTheNewer() {
        val older = taps.tap()
        val newer = taps.tap()
        taps.queue(FILE, newer)
        taps.queue(FILE, older)
        assertTrue(taps.isNewest(FILE, newer))
        assertFalse(taps.isNewest(FILE, older))
    }

    @Test
    fun aTapIsNotNewestOnASlotItWasNotQueuedOn() {
        val t = taps.tap()
        taps.queue(FILE, t)
        assertFalse(taps.isNewest(APP, t))
    }

    @Test
    fun tapsAreNumberedInOrder() {
        val first = taps.tap()
        val second = taps.tap()
        assertTrue(second > first)
    }

    @Test
    fun runCurrentFileOnTheEntryPointUsesRunAppsRun() {
        val root = File("/p")
        assertEquals(APP, RunTaps.currentFileSlot(File(root, "app.py"), File(root, "app.py")))
        assertEquals(APP, RunTaps.currentFileSlot(File(root, "./app.py"), File(root, "app.py")))
    }

    @Test
    fun runCurrentFileOnAnotherFileOrOnManagePyUsesItsOwnRun() {
        val root = File("/p")
        assertEquals(FILE, RunTaps.currentFileSlot(File(root, "helper.py"), File(root, "app.py")))
        // Run app runs manage.py with runserver; Run current file runs it bare.
        assertEquals(FILE, RunTaps.currentFileSlot(File(root, "manage.py"), File(root, "manage.py")))
        assertEquals(FILE, RunTaps.currentFileSlot(File(root, "app.py"), null))
    }

    private companion object {
        const val APP = PythonToolsPlugin.ACTION_RUN_APP
        const val FILE = PythonToolsPlugin.ACTION_RUN_CURRENT_FILE
    }
}
