package com.appdevforall.python.plugin

import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipButton
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry

internal object PythonToolsDocumentation {

    const val CATEGORY = "plugin_${PythonToolsPlugin.PLUGIN_ID}"
    const val DOCS_ASSET_PATH = "docs"

    fun entries(): List<PluginTooltipEntry> = listOf(
        PluginTooltipEntry(
            tag = tagFor(PythonToolsPlugin.ACTION_RUN_APP),
            summary = "Runs the project. For a plain Python project <code>main.py</code> runs; " +
                "for a Flask project <code>app.py</code> runs.",
            detail = """
                <p>Looks for an entry point in the project root and runs the first one it finds:</p>
                <ol>
                  <li><code>app.py</code> - a Flask app</li>
                  <li><code>main.py</code> - a plain Python project</li>
                  <li><code>manage.py</code> - started with <code>runserver</code></li>
                  <li><code>__main__.py</code></li>
                  <li><code>wsgi.py</code></li>
                </ol>
                <p>The program runs in the <b>Terminal</b>, where you can answer its
                <code>input()</code> questions. Press <b>Ctrl+C</b> to stop it, or tap Run again to
                stop it and start a new run.</p>
                <p>If the program stops because a module is missing (an error it did not catch) and
                the project has a <code>requirements.txt</code>, the dependencies are installed for you
                and you are asked to tap Run again.</p>
            """.trimIndent(),
            buttons = buttons("run-app"),
        ),
        PluginTooltipEntry(
            tag = tagFor(PythonToolsPlugin.ACTION_RUN_CURRENT_FILE),
            summary = "Runs the Python file open in the editor, leaving the project entry point alone.",
            detail = """
                <p>Appears only while a <code>.py</code> file is open, and runs exactly that file -
                useful for a script that is not the project entry point.</p>
                <p>The file runs in the <b>Terminal</b>, where you can answer its <code>input()</code>
                questions. Press <b>Ctrl+C</b> to stop it, or tap Run current file again to restart it.
                If the open file is the one Run app runs, such as <code>app.py</code>, it restarts Run
                app's run instead of starting a second copy. Missing dependencies are installed from
                <code>requirements.txt</code> just as they are for Run app.</p>
            """.trimIndent(),
            buttons = buttons("run-current-file"),
        ),
        PluginTooltipEntry(
            tag = tagFor(PythonToolsPlugin.ACTION_SYNC_DEPS),
            summary = "Downloads and installs dependencies from requirements.txt (if present).",
            detail = """
                <p>Runs <code>pip install -r requirements.txt</code> in the project root and streams
                pip's output into <b>Build Output</b>.</p>
                <p>The same install runs on its own when a run fails because a module is missing, so
                reach for this button after you edit <code>requirements.txt</code> yourself. The install
                is stopped after 30 minutes.</p>
                <p><code>numpy</code> and <code>torch</code> come from Code on the Go's own package server,
                because PyPI has no Android version. NumPy uses about 40 MB of storage. PyTorch needs 1 GB
                of free space to install, and then uses about 420 to 520 MB.</p>
            """.trimIndent(),
            buttons = buttons("install-requirements"),
        ),
        PluginTooltipEntry(
            tag = tagFor(PythonToolsPlugin.ACTION_TEST),
            summary = "Runs the test suite with pytest, installing pytest first if it is missing.",
            detail = """
                <p>Runs <code>python -m pytest -q</code> in the project root. When pytest is not
                installed yet it is fetched with pip before the tests start, which needs an internet
                connection. When the project has no tests yet, it says so instead of failing, and when a test
                file has no test functions it says that. If pytest cannot load a test file or <code>conftest.py</code>
                because a module is missing, Run tests looks in your project folder (<code>app.models</code> is
                <code>app/models.py</code>). If that file is there it says so, and if <code>app</code> is there but
                <code>models.py</code> is missing it names it. When a Python file, or a folder of Python files, with the module's name is
                elsewhere in the project, such as under <code>src</code> or in another test folder, it asks you to
                check the module's name and folder, and nothing is installed. If the missing name has capital
                letters and a Python file or folder in the project folder has it with different ones
                (<code>utils.py</code> for <code>import Utils</code>), it names it and asks you to match the case:
                at once for a submodule of your package and for <code>main</code>, <code>app</code> and
                <code>config</code>; for any other name, with a <code>requirements.txt</code>, it installs that
                first, since a package can have such a name too, and also says so if the install fails. If <code>main</code>,
                <code>app</code> or <code>config</code>, which the templates import, is missing, it asks you to check
                the file name, and nothing is installed. Otherwise, without a <code>requirements.txt</code>, it asks
                you to check the module's name or <code>requirements.txt</code>. When the project has a <code>requirements.txt</code>, the dependencies
                are installed for you (once per module, and again after you edit it) and you are asked to tap Run
                tests again. If the install fails, the message says why, and that you need an internet connection
                when that is the cause. If the module is still missing, it asks you to check its
                name or <code>requirements.txt</code>. If
                you tap Run tests while the install is still running, you are asked to wait. For any other
                missing-module problem, tap
                <b>Install requirements</b>.</p>
                <p>Results stream into <b>Build Output</b>. The run is stopped after 10 minutes.</p>
            """.trimIndent(),
            buttons = buttons("run-tests"),
        ),
    )

    fun tagFor(actionId: String): String = "${PythonToolsPlugin.PLUGIN_ID}.$actionId"

    private fun buttons(anchor: String): List<PluginTooltipButton> = listOf(
        PluginTooltipButton(
            description = "How this command works",
            uri = "index.html#$anchor",
            order = 0,
        ),
        PluginTooltipButton(
            description = "About Code on the Go plugins",
            uri = "i/plugins-adfa.html",
            order = 1,
            directPath = true,
        ),
    )
}
