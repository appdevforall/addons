package com.appdevforall.python.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunFailureTest {

    private var requirementsReads = 0

    private fun missing(output: String, requirements: List<String>? = null): Boolean =
        RunFailure.isMissingDependency(output) { requirementsReads++; requirements }

    @Test
    fun anUncaughtMissingModuleCounts() {
        assertTrue(missing(PLAIN))
        assertEquals(0, requirementsReads)
    }

    @Test
    fun djangosImportErrorRaisedFromTheMissingModuleCounts() {
        assertTrue(missing(DJANGO))
    }

    @Test
    fun aMissingModuleWhoseHandlerFailedCounts() {
        assertTrue(missing(DURING_HANDLING))
    }

    @Test
    fun aCaughtAndPrintedMissingModuleFollowedByAnotherFailureDoesNotCount() {
        assertFalse(missing(CAUGHT_THEN_OTHER))
    }

    @Test
    fun aMissingModuleMessagePrintedWithoutATracebackDoesNotCount() {
        assertFalse(missing("python main.py\nNo module named 'yaml'\nPlease install yaml."))
    }

    @Test
    fun aSourceLineThatNamesModuleNotFoundErrorDoesNotCount() {
        val output = """
            python main.py
            Traceback (most recent call last):
              File "main.py", line 7, in <module>
                except ModuleNotFoundError:
            ValueError: bad value
        """.trimIndent()
        assertFalse(missing(output))
    }

    @Test
    fun cannotImportNameFromAListedPackageCounts() {
        assertTrue(missing(CANNOT_IMPORT, listOf("flask==2.0.1", "Werkzeug>=2.2  # pinned for flask")))
    }

    @Test
    fun cannotImportNameFromAnUnlistedPackageDoesNotCount() {
        assertFalse(missing(CANNOT_IMPORT, listOf("flask==2.0.1", "-r werkzeug.txt")))
        assertFalse(missing(CANNOT_IMPORT, null))
    }

    @Test
    fun cannotImportNameCaughtEarlierDoesNotCount() {
        val output = CANNOT_IMPORT + "\nfalling back\n" + OTHER_FAILURE
        assertFalse(missing(output, listOf("werkzeug")))
        // requirements.txt is read only when the final traceback has such an error.
        assertEquals(0, requirementsReads)
    }

    @Test
    fun aTracebackAfterTextPrintedWithoutANewlineCounts() {
        // print("Loading...", end="") and then the import fails: the header shares the line.
        assertTrue(missing(PLAIN.replace("Hello\nTraceback", "Hello\nLoading...Traceback")))
    }

    @Test
    fun aMissingModuleInsideAnExceptionGroupCounts() {
        assertTrue(missing(GROUP))
    }

    @Test
    fun aTracebackPrintedWhileShuttingDownIsReadWithTheOneBefore() {
        val output = PLAIN + """

            Exception ignored in: <function Cache.__del__ at 0x7b2c>
            Traceback (most recent call last):
              File "/storage/emulated/0/CodeOnTheGoProjects/Shop/cache.py", line 9, in __del__
            NameError: name 'log' is not defined
        """.trimIndent()
        assertTrue(missing(output))
    }

    @Test
    fun aCaughtTracebackFollowedByMoreOutputDoesNotCount() {
        // traceback.print_exc(), print("Running without yaml."), sys.exit(1)
        assertFalse(missing(PLAIN + "\nRunning without yaml."))
    }

    @Test
    fun aCaughtTracebackThatEndsTheOutputStillCounts() {
        // The documented limit: traceback.print_exc() then sys.exit(1) looks like a program that stopped on it.
        assertTrue(missing(PLAIN))
    }

    @Test
    fun anExceptionWithAMessageOfSeveralLinesAtTheEndDoesNotCount() {
        val output = PLAIN.replace("ModuleNotFoundError: No module named 'requests'", "ModuleNotFoundError: No module named 'requests'\nInstall it with pip.")
        assertFalse(missing(output))
    }

    @Test
    fun aThreadTracebackAfterOtherOutputIsNotJoinedToAnEarlierCaughtOne() {
        val output = PLAIN + """

            Running without requests.
            Exception in thread Thread-1 (work):
            Traceback (most recent call last):
              File "main.py", line 9, in work
                print(1 / 0)
            ZeroDivisionError: division by zero
        """.trimIndent()
        assertFalse(missing(output))
        assertEquals(listOf("ZeroDivisionError: division by zero"), RunFailure.finalExceptionLines(output))
    }

    @Test
    fun python313sDeallocatorWordingIsReadWithTheTracebackBefore() {
        val output = PLAIN + """

            Exception ignored while calling deallocator <function Cache.__del__ at 0x7b2c>:
            Traceback (most recent call last):
              File "/storage/emulated/0/CodeOnTheGoProjects/Shop/cache.py", line 9, in __del__
            NameError: name 'log' is not defined
        """.trimIndent()
        assertTrue(missing(output))
    }

    @Test
    fun aSubExceptionThatWasNeverRaisedCounts() {
        val output = """
            python main.py
              + Exception Group Traceback (most recent call last):
              |   File "main.py", line 3, in <module>
              |     raise ExceptionGroup("eg", [ModuleNotFoundError("No module named 'x'")])
              | ExceptionGroup: eg (1 sub-exception)
              +-+---------------- 1 ----------------
                | ModuleNotFoundError: No module named 'x'
                +------------------------------------
        """.trimIndent()
        assertTrue(missing(output))
    }

    @Test
    fun aGroupCutShortCounts() {
        val output = GROUP.replace(
            "    +------------------------------------",
            "    +---------------- ... ----------------\n    | and 85 more exceptions\n    +------------------------------------",
        )
        assertTrue(missing(output))
    }

    @Test
    fun aGroupFrameLineThatStartsWithAnOperatorStaysAFrame() {
        // The failing statement spans two lines, and the last, right before the exception line, starts with "+".
        val output = GROUP.replace("    |     import aiohttp", "    |     total = (prices\n    |     + __import__('aiohttp').x)")
        assertTrue(missing(output))
    }

    @Test
    fun anIndentedTableAfterACaughtTracebackIsTheProgramsOutput() {
        // With no exception group in the output, nothing is read as a group's margin or rules.
        assertFalse(missing(CAUGHT + "\n  +------+-------+\n  | item | price |\n  +------+-------+"))
    }

    @Test
    fun aGroupAfterTextPrintedWithoutANewlineCounts() {
        assertTrue(missing(GROUP.replace("\n  + Exception Group", "\nLoading...  + Exception Group")))
        assertTrue(missing(GROUP.replace("\n  + Exception Group", "\n^C  + Exception Group")))
    }

    @Test
    fun aNestedGroupCounts() {
        assertTrue(missing(NESTED))
    }

    @Test
    fun aMissingModuleChainedBeforeAGroupCounts() {
        // The group's own sub-exception has a traceback; the chain is read from the group's header, not from it.
        val output = DURING_HANDLING.substringBefore("Traceback (most recent call last):\n  File \"main.py\", line 4") + """
              + Exception Group Traceback (most recent call last):
              |   File "main.py", line 8, in <module>
              |     raise ExceptionGroup("setup", errors)
              | ExceptionGroup: setup (1 sub-exception)
              +-+---------------- 1 ----------------
                | Traceback (most recent call last):
                |   File "main.py", line 5, in check
                |     raise ValueError("no config")
                | ValueError: no config
                +------------------------------------
        """.trimIndent().prependIndent("  ")
        assertTrue(missing(output))
    }

    @Test
    fun aGroupAtTheEndOfAChainCounts() {
        assertTrue(missing(CHAIN_THEN_GROUP))
    }

    @Test
    fun aReportAtShutdownAfterAGroupIsReadWithIt() {
        assertTrue(missing(CHAIN_THEN_GROUP + "\n" + DEALLOCATOR))
    }

    @Test
    fun anAtexitReportIsReadWithTheTracebackBefore() {
        // Python 3.11 and 3.12, then 3.13 on, which ends the line with ":".
        assertTrue(missing(PLAIN + "\n" + ATEXIT.replace("<intro>", "Exception ignored in atexit callback: <function f at 0x76bd86bda5c0>")))
        assertTrue(missing(GROUP + "\n" + ATEXIT.replace("<intro>", "Exception ignored in atexit callback <function f at 0x7f12d0e2b530>:")))
    }

    @Test
    fun anyOtherReportPythonPrintsIsReadWithTheTracebackBefore() {
        // A ctypes callback's error, in Python 3.11 and 3.12, then 3.13 on.
        assertTrue(missing(PLAIN + "\n" + ATEXIT.replace("<intro>", "Exception ignored on calling ctypes callback function: <function f at 0x7cba27d21260>")))
        assertTrue(missing(PLAIN + "\n" + ATEXIT.replace("<intro>", "Exception ignored while calling ctypes callback function <function f at 0x7c450e02b530>:")))
    }

    @Test
    fun aThreadsTracebackAtTheEndIsReadWithTheOneBefore() {
        assertTrue(missing(PLAIN + "\n" + ATEXIT.replace("<intro>", "Exception in thread Thread-1 (worker):")))
    }

    @Test
    fun aLineOfTheProgramsOwnThatLooksLikeAReportIntroDoesNotJoin() {
        assertFalse(missing(CAUGHT + "\nException ignored, using defaults\n" + OTHER_FAILURE))
        assertFalse(missing(CAUGHT + "\nException in thread pool, retrying\n" + OTHER_FAILURE))
        assertFalse(missing(CAUGHT + "\nException ignored for now\n" + OTHER_FAILURE))
    }

    @Test
    fun aLoneHeaderIsNotATraceback() {
        assertFalse(missing("python main.py\nTraceback (most recent call last):"))
        assertFalse(missing("python main.py\nTraceback (most recent call last):\n\n"))
    }

    @Test
    fun aSyntaxErrorInAnImportedFileIsNotAMissingModule() {
        val output = """
            python main.py
            Traceback (most recent call last):
              File "/storage/emulated/0/CodeOnTheGoProjects/Shop/main.py", line 1, in <module>
                import helper
              File "/storage/emulated/0/CodeOnTheGoProjects/Shop/helper.py", line 2
                x = (
                    ^
            SyntaxError: '(' was never closed
        """.trimIndent()
        assertFalse(missing(output))
        assertEquals(listOf("SyntaxError: '(' was never closed"), RunFailure.finalExceptionLines(output))
    }

    @Test
    fun aWarningPythonPrintsAfterTheTracebackHidesIt() {
        // The documented limit: lines Python itself prints after the traceback look like the program's own output.
        assertFalse(missing(PLAIN + "\nsys:1: RuntimeWarning: coroutine 'main' was never awaited"))
    }

    @Test
    fun theFinalChainIsAllOfItsTracebacks() {
        assertEquals(
            listOf(
                "ModuleNotFoundError: No module named 'django'",
                "ImportError: Couldn't import Django. Are you sure it's installed and available on your PYTHONPATH environment variable? Did you forget to activate a virtual environment?",
            ),
            RunFailure.finalExceptionLines(DJANGO),
        )
    }

    @Test
    fun aTracebackBeforeOtherOutputIsNotPartOfTheFinalChain() {
        assertEquals(listOf("ZeroDivisionError: division by zero"), RunFailure.finalExceptionLines(CAUGHT_THEN_OTHER))
    }

    @Test
    fun noTracebackMeansNoExceptionLines() {
        assertEquals(emptyList<String>(), RunFailure.finalExceptionLines(""))
        assertEquals(emptyList<String>(), RunFailure.finalExceptionLines("python main.py\nHello"))
    }

    private companion object {
        val PLAIN = """
            python main.py
            Hello
            Traceback (most recent call last):
              File "/storage/emulated/0/CodeOnTheGoProjects/Shop/main.py", line 1, in <module>
                import requests
            ModuleNotFoundError: No module named 'requests'
        """.trimIndent()

        val DJANGO = """
            python manage.py runserver
            Traceback (most recent call last):
              File "manage.py", line 11, in main
                from django.core.management import execute_from_command_line
            ModuleNotFoundError: No module named 'django'

            The above exception was the direct cause of the following exception:

            Traceback (most recent call last):
              File "manage.py", line 22, in <module>
                main()
              File "manage.py", line 13, in main
                raise ImportError(
            ImportError: Couldn't import Django. Are you sure it's installed and available on your PYTHONPATH environment variable? Did you forget to activate a virtual environment?
        """.trimIndent()

        val DURING_HANDLING = """
            python main.py
            Traceback (most recent call last):
              File "main.py", line 2, in <module>
                import yaml
            ModuleNotFoundError: No module named 'yaml'

            During handling of the above exception, another exception occurred:

            Traceback (most recent call last):
              File "main.py", line 4, in <module>
                prnt("no yaml")
            NameError: name 'prnt' is not defined
        """.trimIndent()

        val OTHER_FAILURE = """
            Traceback (most recent call last):
              File "main.py", line 9, in <module>
                print(1 / 0)
            ZeroDivisionError: division by zero
        """.trimIndent()

        val CAUGHT_THEN_OTHER = """
            python main.py
            Traceback (most recent call last):
              File "main.py", line 3, in <module>
                import yaml
            ModuleNotFoundError: No module named 'yaml'
            Falling back to JSON
        """.trimIndent() + "\n" + OTHER_FAILURE

        val CAUGHT = """
            python main.py
            Traceback (most recent call last):
              File "main.py", line 3, in <module>
                import yaml
            ModuleNotFoundError: No module named 'yaml'
        """.trimIndent()

        // Python 3.12's output, shortened, as are the two below.
        val NESTED = """
            python main.py
              + Exception Group Traceback (most recent call last):
              |   File "main.py", line 7, in <module>
              |     raise ExceptionGroup("outer", [inner, ValueError("v")])
              | ExceptionGroup: outer (2 sub-exceptions)
              +-+---------------- 1 ----------------
                | ExceptionGroup: inner (1 sub-exception)
                +-+---------------- 1 ----------------
                  | Traceback (most recent call last):
                  |   File "main.py", line 4, in <module>
                  |     f()
                  |   File "main.py", line 2, in f
                  |     import aiohttp
                  | ModuleNotFoundError: No module named 'aiohttp'
                  +------------------------------------
                +---------------- 2 ----------------
                | ValueError: v
                +------------------------------------
        """.trimIndent()

        val CHAIN_THEN_GROUP = """
            python main.py
            Traceback (most recent call last):
              File "main.py", line 2, in <module>
                {}["k"]
                ~~^^^^^
            KeyError: 'k'

            During handling of the above exception, another exception occurred:

              + Exception Group Traceback (most recent call last):
              |   File "main.py", line 9, in <module>
              |     raise ExceptionGroup("tasks", [e])
              | ExceptionGroup: tasks (1 sub-exception)
              +-+---------------- 1 ----------------
                | Traceback (most recent call last):
                |   File "main.py", line 5, in g
                |     import aiohttp
                | ModuleNotFoundError: No module named 'aiohttp'
                +------------------------------------
        """.trimIndent()

        val ATEXIT = """
            <intro>
            Traceback (most recent call last):
              File "main.py", line 3, in f
                raise RuntimeError("bye")
            RuntimeError: bye
        """.trimIndent()

        val DEALLOCATOR = """
            Exception ignored in: <function C.__del__ at 0x7cb9dfa1cfe0>
            Traceback (most recent call last):
              File "main.py", line 3, in __del__
            RuntimeError: cleanup
        """.trimIndent()

        // Python 3.11+, a coroutine in an asyncio TaskGroup.
        val GROUP = """
            python main.py
              + Exception Group Traceback (most recent call last):
              |   File "main.py", line 12, in <module>
              |     asyncio.run(main())
              | ExceptionGroup: unhandled errors in a TaskGroup (1 sub-exception)
              +-+---------------- 1 ----------------
                | Traceback (most recent call last):
                |   File "main.py", line 4, in fetch
                |     import aiohttp
                | ModuleNotFoundError: No module named 'aiohttp'
                +------------------------------------
        """.trimIndent()

        val CANNOT_IMPORT = """
            python app.py
            Traceback (most recent call last):
              File "app.py", line 1, in <module>
                from flask import Flask
              File "/data/data/org.appdevforall.codeonthego/files/usr/lib/python3.12/site-packages/flask/app.py", line 28, in <module>
                from werkzeug.urls import url_quote
            ImportError: cannot import name 'url_quote' from 'werkzeug.urls' (/data/data/org.appdevforall.codeonthego/files/usr/lib/python3.12/site-packages/werkzeug/urls.py)
        """.trimIndent()
    }
}
