package org.appdevforall.sqliteexplorer

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import org.appdevforall.sqliteexplorer.core.Cell
import org.appdevforall.sqliteexplorer.core.CancelToken
import org.appdevforall.sqliteexplorer.core.Database
import org.appdevforall.sqliteexplorer.core.Endpoint
import org.appdevforall.sqliteexplorer.core.EndpointChoice
import org.appdevforall.sqliteexplorer.core.Explorer
import org.appdevforall.sqliteexplorer.core.FailedEndpoints
import org.appdevforall.sqliteexplorer.core.McpException
import org.appdevforall.sqliteexplorer.core.Problems
import org.appdevforall.sqliteexplorer.core.QueryPage
import org.appdevforall.sqliteexplorer.core.Schema
import org.appdevforall.sqliteexplorer.core.Sql
import org.appdevforall.sqliteexplorer.core.TokenRejectedException
import org.appdevforall.sqliteexplorer.core.UnreachableException

/**
 * The SQLite Explorer screen. Views are built in code, so there is no layout to inflate against the host's
 * resources; every text size is in sp and every gap in dp, inside scroll views, so the screen holds up at 2x font
 * scale. It shows one page at a time from a small back stack: connect, databases, one database, rows or text.
 */
private sealed class Page {
    object Connect : Page()

    /** The apps a Connect listed, kept so a recreation shows the same choice without looking again. */
    class Choose(val endpoints: List<Endpoint>) : Page()

    object Databases : Page()

    class OneDatabase(val database: Database) : Page()

    class Query(val database: Database) : Page()

    /**
     * Rows of [sql]: a table's rows, or a typed query's result. [earlier] holds the offsets of the pages before this
     * one, since a page the server ends early (its 4 MiB limit) is shorter than the page size.
     */
    class Rows(val database: Database, val title: String, val sql: String, val offset: Long = 0, val earlier: List<Long> = emptyList()) : Page() {
        /** The page read, kept so Back from a cell and a recreation show it instead of running the query again. */
        var result: QueryPage? = null
    }

    class Text(val title: String, val body: String, val monospace: Boolean) : Page()

    /** Stats or an integrity check: its own page, so it never cancels the database page's schema load. */
    class Report(val database: Database, val kind: ReportKind) : Page() {
        /** The finished result, kept so a recreation shows it instead of running the check again. */
        var body: String? = null
        var monospace = false
    }
}

private enum class ReportKind { STATS, QUICK_CHECK, FULL_CHECK }

/** What the screen shows. It outlives the Fragment, so recreation (a font-scale change, a rotation) keeps the page. */
private object ScreenState {
    val stack = ArrayList<Page>()
    var queryText = ""

    /** A connection check that hasn't finished. A recreation cancels it, so the recreated screen runs it again. */
    var checkPending = false

    /**
     * The endpoints that failed as unreachable or with a refused token: Connect skips them. Not persisted.
     */
    val failed = FailedEndpoints()

    /** What the last Connect listed, so a failure can tell whether there is another app to switch to. */
    var listed: List<Endpoint> = emptyList()
}

class ExplorerFragment : Fragment() {
    private val stack get() = ScreenState.stack
    private var scope: CoroutineScope? = null
    private var running: Job? = null

    /** The last failure's message and buttons, removed before the next load so they don't pile up. */
    private val problemViews = ArrayList<View>()
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var backButton: Button
    private var queryText: String
        get() = ScreenState.queryText
        set(value) {
            ScreenState.queryText = value
        }
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goBack()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        backButton = button(ctx, "Back", Help.BACK) { goBack() }
        spinner = ProgressBar(ctx).apply { visibility = View.GONE }
        status = text(ctx, "", 14f, tooltip = Help.STATUS)
        content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
            addView(backButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Below the content: shown above it, they pushed every button down while a page loaded, then vanished.
            addView(content)
            addView(spinner)
            addView(status)
        }
        return ScrollView(ctx).apply {
            isFillViewport = true
            addView(column)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, back)
        // Disabling the plugin drops the connection; a stack left from before then would show pages that can't load.
        if (stack.isEmpty() || (Connection.explorer == null && stack.first() != Page.Connect)) {
            stack.clear()
            stack += if (Connection.explorer != null) Page.Databases else Page.Connect
        }
        val endpoint = Connection.endpoint
        if (savedInstanceState == null && endpoint != null) ScreenState.checkPending = true
        if (ScreenState.checkPending && endpoint != null) {
            // Opened anew, or recreated before an earlier check finished: the connection may belong to a project that is no longer open, or to an app
            // that restarted with a new port and token. Code on the Go lists only the open project's apps, so keep
            // the connection only if it is still among them.
            // No page to go back to while checking: going back within the explorer would show the retained page unchecked.
            // System Back therefore falls through to the activity and closes the explorer, as on any root page, and
            // reopening checks again. show() sets both from the stack once the check is done.
            backButton.visibility = View.GONE
            back.isEnabled = false
            // A failed lookup counts as a mismatch: the Connect page then shows why, and its Connect button tries again.
            load("Checking the app...", { runCatching { Connection.endpoints() } }) { lookup ->
                ScreenState.checkPending = false
                val endpoints = lookup.getOrNull().orEmpty()
                if (endpoints.any { it.applicationId == endpoint.applicationId && it.port == endpoint.port && it.token == endpoint.token }) {
                    show()
                } else {
                    reconnect()
                    lookup.exceptionOrNull()?.let { e ->
                        addProblem(text(requireContext(), Problems.describe(e).message, 15f, tooltip = Help.STATUS))
                    }
                }
            }
            return
        }
        show()
    }

    override fun onDestroyView() {
        scope?.cancel()
        scope = null
        running = null
        super.onDestroyView()
    }

    private fun push(page: Page) {
        stack += page
        show()
    }

    /** Replaces the top page, for paging through rows. */
    private fun replace(page: Page) {
        stack[stack.size - 1] = page
        show()
    }

    private fun goBack() {
        if (stack.size <= 1) return
        stack.removeAt(stack.size - 1)
        show()
    }

    private fun show() {
        if (view == null) return
        // Every load of the page being left, not only the latest: one that finished later would write into this page.
        scope?.coroutineContext?.cancelChildren()
        running = null
        spinner.visibility = View.GONE
        status.text = ""
        content.removeAllViews()
        problemViews.clear()
        backButton.visibility = if (stack.size > 1) View.VISIBLE else View.GONE
        back.isEnabled = stack.size > 1
        when (val page = stack.last()) {
            Page.Connect -> showConnect()
            is Page.Choose -> showChoose(page)
            Page.Databases -> showDatabases()
            is Page.OneDatabase -> showDatabase(page.database)
            is Page.Query -> showQuery(page.database)
            is Page.Rows -> showRows(page)
            is Page.Text -> showText(page)
            is Page.Report -> showReport(page)
        }
    }

    /**
     * Runs [work] on a background thread, with the spinner up, then [done] on the main thread. A failure shows its
     * message, with a Reconnect button when reconnecting can help.
     */
    private fun <T> load(what: String, work: (Explorer?) -> T, done: (T) -> Unit) {
        val scope = scope ?: return
        running?.cancel()
        clearProblem()
        spinner.visibility = View.VISIBLE
        status.text = what
        running = scope.launch {
            // After a few seconds, say why the wait may be long. A child of this job: it ends with it, and show() clears the text.
            val hint = launch {
                delay(Problems.FROZEN_HINT_DELAY_MS)
                status.text = Problems.waiting(what, Problems.FROZEN_HINT_DELAY_MS)
            }
            // The endpoint this call uses, read now: a failure arrives later, when Connection may point elsewhere.
            val used = Connection.endpoint
            val explorer = Connection.explorer
            try {
                // supervisorScope so a failed call is rethrown here, not cancelling the screen's scope.
                val result =
                    supervisorScope {
                        val token = CancelToken()
                        val call = async(Dispatchers.IO) { if (explorer == null) work(null) else explorer.using(token) { work(explorer) } }
                        try {
                            call.await()
                        } catch (e: CancellationException) {
                            // Cancelling the coroutine would not stop the blocked read, which holds the client's lock
                            // against the next call: abort the connection.
                            token.cancel()
                            throw e
                        }
                    }
                spinner.visibility = View.GONE
                status.text = ""
                done(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Throwable, not Exception: an Error (OutOfMemoryError on a huge page) would otherwise crash the IDE.
                spinner.visibility = View.GONE
                status.text = ""
                val problem = Problems.describe(e)
                // A remembered app that isn't running would be picked again on every reconnect, leaving no way to reach
                // the project's other apps; forgetting it lets Connect ask again. Code on the Go keeps listing the
                // stopped app, so Connect must also skip that endpoint (see EndpointChoice.choose).
                val unusable = e is UnreachableException || e is TokenRejectedException
                if (unusable) {
                    prefs().edit().remove(PREF_APP).apply()
                    used?.let { ScreenState.failed.mark(it) }
                }
                // Under the page's heading, where the result would have been, not above it.
                addProblem(text(requireContext(), problem.message, 15f, tooltip = Help.STATUS))
                if (problem.reconnect) {
                    addProblem(button(requireContext(), "Reconnect", Help.CONNECT) { reconnect() })
                }
                // A timeout leaves the app unmarked (it may only be frozen), but a remembered app that times out would be
                // picked again by Reconnect: offer another app if one is listed.
                val canSwitch =
                    when {
                        unusable -> ScreenState.failed.countUsable(ScreenState.listed) > 1
                        e is SocketTimeoutException -> ScreenState.failed.countOthers(ScreenState.listed, used?.applicationId) > 0
                        else -> false
                    }
                if (canSwitch) {
                    addProblem(button(requireContext(), "Switch app", Help.SWITCH_APP) { switchApp() })
                }
            } finally {
                hint.cancel()
            }
        }
    }

    private fun switchApp() {
        prefs().edit().remove(PREF_APP).apply()
        reconnect()
    }

    private fun addProblem(view: View) {
        problemViews += view
        content.addView(view)
    }

    private fun clearProblem() {
        problemViews.forEach { content.removeView(it) }
        problemViews.clear()
    }

    /** The explorer, or a failure that offers to reconnect: the plugin was disabled, or the screen outlived it. */
    private fun connected(explorer: Explorer?): Explorer = explorer ?: throw McpException("Not connected to the app.")

    private fun reconnect() {
        ScreenState.checkPending = false
        Connection.forget()
        stack.clear()
        stack += Page.Connect
        show()
    }

    private fun showConnect() {
        val ctx = requireContext()
        content.addView(heading(ctx, "Connect", Help.CONNECT))
        content.addView(
            text(
                ctx,
                "Reads the databases of the open project's app while its debug build runs. It only reads: nothing here " +
                    "changes the app's data.",
                16f,
                tooltip = Help.MENU,
            ),
        )
        content.addView(button(ctx, "Connect", Help.CONNECT) { connect() })
    }

    private fun connect() {
        load("Looking for the app...", { Connection.endpoints() }) { endpoints ->
            // An endpoint no longer listed has been replaced or removed: forget its failure.
            ScreenState.failed.retainListed(endpoints)
            ScreenState.listed = endpoints
            when (val outcome = EndpointChoice.choose(endpoints, prefs().getString(PREF_APP, null), ScreenState.failed.snapshot())) {
                EndpointChoice.Outcome.NoneReported -> {
                    addProblem(text(requireContext(), Problems.NO_PROJECT_OR_APP, 15f, tooltip = Help.STATUS))
                    addProblem(button(requireContext(), "Try again", Help.CONNECT) { connect() })
                }
                is EndpointChoice.Outcome.One -> choose(outcome.endpoint)
                is EndpointChoice.Outcome.Stale -> {
                    addProblem(text(requireContext(), Problems.stale(outcome.endpoints.map { it.applicationId }), 15f, tooltip = Help.STATUS))
                    // Once, not in a loop: an app may have reported before its server listened. A failure marks it again.
                    addProblem(
                        button(requireContext(), "Try again", Help.CONNECT) {
                            ScreenState.failed.forget(outcome.endpoints)
                            connect()
                        },
                    )
                }
                // Above Connect, not in place of it: a stack whose root isn't Connect is cleared while disconnected.
                is EndpointChoice.Outcome.Several -> push(Page.Choose(outcome.endpoints))
            }
        }
    }

    private fun showChoose(page: Page.Choose) {
        val ctx = requireContext()
        content.addView(heading(ctx, "Choose the app", Help.APP))
        page.endpoints.forEach { endpoint -> content.addView(button(ctx, endpoint.applicationId, Help.APP) { choose(endpoint) }) }
    }

    private fun choose(endpoint: Endpoint) {
        try {
            // The app is remembered by showDatabases once its first request succeeds: use() makes no request.
            Connection.use(endpoint)
        } catch (e: RuntimeException) {
            // An unusable token, or the plugin disabled during the lookup.
            status.text = e.message
            return
        }
        stack.clear()
        stack += Page.Databases
        show()
    }

    private fun showDatabases() {
        val ctx = requireContext()
        content.addView(heading(ctx, "Databases of ${Connection.endpoint?.applicationId ?: "the app"}", Help.DATABASES))
        val prefs = prefs()
        val app = Connection.endpoint?.applicationId
        val remember: (String) -> Unit = { id -> prefs.edit().putString(PREF_APP, id).apply() }
        load("Reading the app's databases...", { connected(it).databases() }) { databases ->
            // Here, on the main thread and only for the current request: a stale load never gets this far.
            EndpointChoice.commitVerified(app, ScreenState.failed, remember)
            if (databases.isEmpty()) {
                content.addView(text(ctx, "The app has no database open yet. Use the app until it opens one, then refresh.", 16f, tooltip = Help.DATABASES))
            }
            databases.forEach { database ->
                if (database.available) {
                    content.addView(button(ctx, database.name, Help.DATABASES) { push(Page.OneDatabase(database)) })
                } else {
                    content.addView(text(ctx, "${database.name} (not available)", 16f, tooltip = Help.UNAVAILABLE))
                }
            }
            addPairs(
                ctx,
                button(ctx, "Refresh", Help.REFRESH) { show() },
                button(ctx, "Switch app", Help.SWITCH_APP) { switchApp() },
            )
        }
    }

    private fun showDatabase(database: Database) {
        val ctx = requireContext()
        content.addView(heading(ctx, database.name, Help.DATABASES))
        content.addView(text(ctx, database.path, 13f, tooltip = Help.DATABASES))
        addPairs(
            ctx,
            button(ctx, "Query", Help.QUERY) { push(Page.Query(database)) },
            button(ctx, "Stats", Help.STATS) { push(Page.Report(database, ReportKind.STATS)) },
            button(ctx, "Quick integrity check", Help.INTEGRITY) { push(Page.Report(database, ReportKind.QUICK_CHECK)) },
            button(ctx, "Full integrity check", Help.INTEGRITY) { push(Page.Report(database, ReportKind.FULL_CHECK)) },
        )
        load("Reading the schema...", { connected(it).schema(database.path) }) { schema -> addSchema(ctx, database, schema) }
    }

    private fun addSchema(ctx: Context, database: Database, schema: Schema) {
        content.addView(heading(ctx, "Tables and views", Help.TABLES))
        val browsable = schema.tables + schema.views
        if (browsable.isEmpty()) content.addView(text(ctx, "None.", 16f, tooltip = Help.TABLES))
        browsable.forEach { entry ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(
                button(ctx, entry.name, Help.TABLES) { push(Page.Rows(database, entry.name, Sql.selectAll(entry.name))) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            entry.sql?.let { sql -> row.addView(button(ctx, "SQL", Help.SCHEMA_SQL) { push(Page.Text(entry.name, sql, monospace = true)) }) }
            content.addView(row)
        }
        val others = schema.indexes + schema.triggers
        if (others.isNotEmpty()) {
            content.addView(heading(ctx, "Indexes and triggers", Help.OTHER_OBJECTS))
            others.forEach { entry ->
                val label = "${entry.name} (${entry.table})"
                val sql = entry.sql
                if (sql == null) {
                    content.addView(text(ctx, "$label: made by SQLite, no statement", 15f, tooltip = Help.OTHER_OBJECTS))
                } else {
                    content.addView(button(ctx, label, Help.OTHER_OBJECTS) { push(Page.Text(entry.name, sql, monospace = true)) })
                }
            }
        }
        if (schema.truncated) content.addView(text(ctx, "The schema is too large to show in full: some entries or statements are cut.", 14f, tooltip = Help.SCHEMA_SQL))
    }

    private fun showReport(page: Page.Report) {
        val ctx = requireContext()
        val database = page.database
        val title = when (page.kind) {
            ReportKind.STATS -> "Stats of ${database.name}"
            ReportKind.QUICK_CHECK -> "Quick check of ${database.name}"
            ReportKind.FULL_CHECK -> "Full check of ${database.name}"
        }
        content.addView(heading(ctx, title, if (page.kind == ReportKind.STATS) Help.STATS else Help.INTEGRITY))
        page.body?.let {
            addBody(ctx, it, page.monospace)
            return
        }
        val done = { body: String, monospace: Boolean ->
            page.body = body
            page.monospace = monospace
            addBody(ctx, body, monospace)
        }
        when (page.kind) {
            ReportKind.STATS -> loadStats(database, done)
            ReportKind.QUICK_CHECK -> loadIntegrity(database, full = false, done)
            ReportKind.FULL_CHECK -> loadIntegrity(database, full = true, done)
        }
    }

    private fun loadStats(database: Database, done: (String, Boolean) -> Unit) {
        load("Reading the stats...", { connected(it).stats(database.path) }) { stats ->
            val lines = ArrayList<String>()
            stats.sizeBytes?.let { lines += "Size: ${size(it)}" }
            if (stats.pageCount != null && stats.pageSize != null) lines += "Pages: ${stats.pageCount} of ${stats.pageSize} bytes"
            stats.freelistCount?.let { lines += "Free pages: $it" }
            stats.rowCounts?.let { counts ->
                lines += ""
                lines += "Rows per table:"
                counts.forEach { (table, n) -> lines += "  $table: $n" }
            }
            stats.rowCountsSkipped?.let { lines += ""; lines += it }
            done(lines.joinToString("\n"), false)
        }
    }

    private fun loadIntegrity(database: Database, full: Boolean, done: (String, Boolean) -> Unit) {
        load(if (full) "Running the full check. On a large database this takes a while..." else "Running the quick check...", { connected(it).integrity(database.path, full) }) { report ->
            val verdict = if (report.ok) "No problems found." else "Problems found:"
            val body = if (report.ok) verdict else verdict + "\n\n" + report.messages.joinToString("\n")
            done(body, !report.ok)
        }
    }

    private fun showQuery(database: Database) {
        val ctx = requireContext()
        content.addView(heading(ctx, "Query ${database.name}", Help.QUERY))
        val field = EditText(ctx).apply {
            id = View.generateViewId()
            setText(queryText)
            hint = "SELECT * FROM table_name WHERE ..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            // Kept as typed, so a recreation keeps a draft that was never run.
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

                    override fun afterTextChanged(s: Editable?) {
                        queryText = s?.toString().orEmpty()
                    }
                },
            )
        }
        content.addView(text(ctx, "One SQL statement", 14f, tooltip = Help.QUERY).apply { labelFor = field.id })
        content.addView(field)
        fun sql(): String? = field.text.toString().trim().also { queryText = it }.ifEmpty { null }
        addPairs(
            ctx,
            button(ctx, "Run", Help.RUN) { sql()?.let { push(Page.Rows(database, "Result", it)) } },
            button(ctx, "Query plan", Help.PLAN) {
                val statement = sql() ?: return@button
                load("Reading the plan...", { connected(it).plan(database.path, statement) }) { plan ->
                    push(Page.Text("Query plan", plan.asTree().joinToString("\n").ifEmpty { "SQLite gave no plan." }, monospace = true))
                }
            },
        )
    }

    private fun showRows(page: Page.Rows) {
        val ctx = requireContext()
        content.addView(heading(ctx, page.title, Help.RESULT))
        page.result?.let {
            addResult(ctx, page, it)
            return
        }
        load("Running the query...", { connected(it).query(page.database.path, page.sql, page.offset, Explorer.DEFAULT_PAGE_SIZE) }) { result ->
            page.result = result
            addResult(ctx, page, result)
        }
    }

    private fun addResult(ctx: Context, page: Page.Rows, result: QueryPage) {
        if (result.columns.isEmpty()) {
            content.addView(text(ctx, "The statement returned no columns.", 16f, tooltip = Help.RESULT))
            return
        }
        val first = result.offset + 1
        val last = result.offset + result.rows.size
        val range = if (result.rows.isEmpty()) "No rows" + if (result.offset > 0) " after row ${result.offset}" else "" else "Rows $first to $last" + if (result.hasMore) " (more follow)" else ""
        content.addView(text(ctx, range, 14f, tooltip = Help.PAGING))
        content.addView(HorizontalScrollView(ctx).apply { addView(table(ctx, result)) })
        if (result.truncatedCells > 0) {
            content.addView(text(ctx, if (result.truncatedCells == 1) "1 value is cut at the server's limit; it ends in an ellipsis." else "${result.truncatedCells} values are cut at the server's limit; they end in an ellipsis.", 14f, tooltip = Help.RESULT))
        }
        val paging = ArrayList<Button>()
        page.earlier.lastOrNull()?.let { previous ->
            paging += button(ctx, "Previous", Help.PAGING) { replace(Page.Rows(page.database, page.title, page.sql, previous, page.earlier.dropLast(1))) }
        }
        result.nextOffset?.let { next ->
            paging += button(ctx, "Next", Help.PAGING) { replace(Page.Rows(page.database, page.title, page.sql, next, page.earlier + page.offset)) }
        }
        addPairs(ctx, *paging.toTypedArray())
    }

    private fun table(ctx: Context, result: QueryPage): TableLayout {
        val table = TableLayout(ctx)
        val header = TableRow(ctx)
        result.columns.forEachIndexed { i, name ->
            val type = result.columnTypes.getOrNull(i)
            header.addView(cellView(ctx, if (type.isNullOrEmpty()) name else "$name\n$type", bold = true).apply { withTooltip(this, Help.COLUMN) })
        }
        table.addView(header)
        result.rows.forEach { row ->
            val tableRow = TableRow(ctx)
            row.forEachIndexed { c, cell ->
                val label = (if (cell.truncated && cell !is Cell.Blob) cell.display + "..." else cell.display).let { if (it.length > PREVIEW_CHARS) it.take(PREVIEW_CHARS) + "..." else it }
                tableRow.addView(
                    cellView(ctx, label, italic = cell == Cell.Null).apply {
                        setOnClickListener { showCell(result.columns[c], cell) }
                        withTooltip(this, Help.CELL)
                    },
                )
            }
            table.addView(tableRow)
        }
        return table
    }

    private fun showCell(column: String, cell: Cell) {
        val body =
            when (cell) {
                is Cell.Blob -> "BLOB, ${cell.size}${if (cell.truncated) ", first ${cell.hex.length / 2} shown" else ""}\n\n" + cell.hex.chunked(2).chunked(16).joinToString("\n") { it.joinToString(" ") }
                is Cell.Text -> cell.value + if (cell.truncated) "\n\n(Cut at the server's limit of 4 KiB.)" else ""
                else -> cell.display
            }
        push(Page.Text(column, body, monospace = cell is Cell.Blob))
    }

    private fun showText(page: Page.Text) {
        val ctx = requireContext()
        content.addView(heading(ctx, page.title, Help.RESULT))
        addBody(ctx, page.body, page.monospace)
    }

    /**
     * Selectable text with no tooltip of its own: a long-press selects, and a tooltip would cover the selection menu.
     * The page's heading carries the help.
     */
    private fun addBody(ctx: Context, body: String, monospace: Boolean) {
        content.addView(
            text(ctx, body, 15f).apply {
                setTextIsSelectable(true)
                if (monospace) typeface = Typeface.MONOSPACE
            },
        )
    }

    private fun prefs() = requireContext().getSharedPreferences("sqlite_explorer", Context.MODE_PRIVATE)

    private fun size(bytes: Long): String = when {
        bytes < 1024 -> "$bytes bytes"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / 1048576.0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun text(ctx: Context, content: String, sp: Float, bold: Boolean = false, tooltip: String? = null) = TextView(ctx).apply {
        text = content
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4))
        if (tooltip != null) withTooltip(this, tooltip)
    }

    private fun heading(ctx: Context, content: String, tooltip: String) =
        text(ctx, content, 18f, bold = true, tooltip = tooltip).apply { setPadding(0, dp(16), 0, dp(4)) }

    /**
     * Adds [buttons] two to a row, each half the width; an odd last one takes the whole row. The two in a row share
     * the taller one's height, so a label that wraps at a large font scale doesn't leave its neighbour short.
     */
    private fun addPairs(ctx: Context, vararg buttons: Button) {
        buttons.toList().chunked(2).forEach { pair ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                // Baseline alignment would push a one-line label down beside a two-line one.
                isBaselineAligned = false
            }
            pair.forEach { row.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)) }
            content.addView(row)
        }
    }

    private fun button(ctx: Context, label: String, tooltip: String, onClick: () -> Unit) = Button(ctx).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
        withTooltip(this, tooltip)
    }

    /** One table cell. Its width grows with its text up to a limit; a longer value wraps, and a tap shows all of it. */
    private fun cellView(ctx: Context, content: String, bold: Boolean = false, italic: Boolean = false) = TextView(ctx).apply {
        text = content
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTypeface(typeface, when {
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        })
        maxWidth = dp(CELL_MAX_WIDTH_DP)
        setPadding(dp(6), dp(4), dp(6), dp(4))
        // A border in the theme's text colour over no fill: editbox_background is white even in dark mode, under light text.
        background = GradientDrawable().apply { setStroke(dp(1), (currentTextColor and 0x00FFFFFF) or 0x80000000.toInt()) }
    }

    /** Long-press shows the tooltip. */
    private fun withTooltip(view: View, tag: String) {
        view.setOnLongClickListener { v ->
            try {
                SqliteExplorerPlugin.tooltips()?.showTooltip(v, Help.CATEGORY, tag)
            } catch (e: RuntimeException) {
                // The host's tooltip service failed; a missing tooltip is better than a crashed IDE.
            } catch (e: LinkageError) {
            }
            true
        }
    }

    private companion object {
        const val PREF_APP = "app"

        /** Characters of a value shown in its cell; the whole value is a tap away. */
        const val PREVIEW_CHARS = 200

        /** A cell's width limit, so one long value does not push the other columns off the screen. */
        const val CELL_MAX_WIDTH_DP = 240
    }
}
