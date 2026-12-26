package org.appdevforall.codeonthego.plugins.aicore.plugin

import android.content.res.Resources
import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.ai.prompt.AssetPromptConfigSource
import org.appdevforall.codeonthego.plugins.aicore.R
import org.appdevforall.codeonthego.plugins.aicore.capabilities.CapabilityMonitor
import org.appdevforall.codeonthego.plugins.aicore.fragments.AiSettingsFragment
import org.appdevforall.codeonthego.plugins.aicore.fragments.ChatFragment
import org.appdevforall.codeonthego.plugins.aicore.prompt.PromptConfigChecks
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.AgentPromptConfig
import org.appdevforall.codeonthego.plugins.aicore.prompt.config.sharedPromptConfig
import org.appdevforall.codeonthego.plugins.aicore.services.LlmInferenceServiceImpl
import org.appdevforall.codeonthego.plugins.aicore.services.ToolSourceRegistryImpl
import org.appdevforall.codeonthego.plugins.aicore.tool.handlers.BuiltInToolHandlers
import org.appdevforall.codeonthego.plugins.aicore.tool.handlers.PathGuard
import org.appdevforall.codeonthego.plugins.aicore.tool.sources.ToolSourceStore
import org.appdevforall.codeonthego.plugins.aicore.viewmodel.ChatViewModelStore
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.MenuItem
import org.appdevforall.codeonthego.plugins.extensions.PluginSettingsEntry
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipButton
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.extensions.SettingsExtension
import org.appdevforall.codeonthego.plugins.extensions.TabItem
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.services.IdeProjectService
import org.appdevforall.codeonthego.plugins.services.LlmInferenceService
import org.appdevforall.codeonthego.plugins.services.SharedServices
import org.appdevforall.codeonthego.plugins.services.ToolSourceRegistry
import java.io.File

class AiCorePlugin : IPlugin, UIExtension, DocumentationExtension, SettingsExtension {

    private lateinit var context: PluginContext
    private var llmService: LlmInferenceService? = null

    companion object {
        /** Must match `plugin.id` in AndroidManifest.xml — keys the host's plugin Context lookup
         *  used by [org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper.getPluginInflater]. */
        const val PLUGIN_ID = "org.appdevforall.codeonthego.plugins.aicore"

        /**
         * Tooltip category for this plugin, in the strict `plugin_<pluginId>` form the host both
         * registers and resolves under; shared by the tab and the AI Settings screen.
         */
        const val TOOLTIP_CATEGORY = "plugin_$PLUGIN_ID"

        const val TOOLTIP_TAG_TAB = "agent_chat_tab"

        // Tags for the interactive controls on the Agent chat screen (see ChatFragment).
        /** The toolbar title, which names the conversation that is on screen. */
        const val TOOLTIP_TAG_CHAT_TITLE = "agent_chat_title"
        const val TOOLTIP_TAG_CONTEXT_FILES = "agent_context_files"
        const val TOOLTIP_TAG_CHAT_INPUT = "agent_chat_input"
        const val TOOLTIP_TAG_CHAT_SEND = "agent_chat_send"
        /** The toolbar button that opens the sidebar; it took the overflow menu's place and tag. */
        const val TOOLTIP_TAG_CHAT_MENU = "agent_chat_menu"
        /** The toolbar button that opens the chat full screen, and closes it again there. */
        const val TOOLTIP_TAG_CHAT_FULL_SCREEN = "agent_chat_full_screen"
        const val TOOLTIP_TAG_CHAT_SESSIONS = "agent_chat_sessions"
        /** The Export entry in a chat row's options menu. */
        const val TOOLTIP_TAG_CHAT_EXPORT = "agent_chat_export"
        /** The Import chat entry in the header's + menu. */
        const val TOOLTIP_TAG_CHAT_IMPORT = "agent_chat_import"

        // Tags for the sidebar's own actions (see ChatSidebarController).
        /** The header's + button, whose menu holds New chat and Import chat. */
        const val TOOLTIP_TAG_SIDEBAR_ADD = "agent_sidebar_add"
        const val TOOLTIP_TAG_SIDEBAR_NEW_CHAT = "agent_sidebar_new_chat"
        const val TOOLTIP_TAG_SIDEBAR_CLEAR_CHAT = "agent_sidebar_clear_chat"
        const val TOOLTIP_TAG_SIDEBAR_SETTINGS = "agent_sidebar_settings"

        // Tags for the approval dialog: the consent gate, so every button carries its own help.
        const val TOOLTIP_TAG_APPROVAL_ACCEPT = "agent_approval_accept"
        const val TOOLTIP_TAG_APPROVAL_CORRECT = "agent_approval_correct"
        const val TOOLTIP_TAG_APPROVAL_DECLINE = "agent_approval_decline"
        const val TOOLTIP_TAG_APPROVAL_CORRECTION_INPUT = "agent_approval_correction_input"
        const val TOOLTIP_TAG_APPROVAL_RUN_NOW = "agent_approval_run_now"
        /** Run Now under a shell command, which is shown uncut and is never granted for the session. */
        const val TOOLTIP_TAG_APPROVAL_RUN_COMMAND = "agent_approval_run_command"
        const val TOOLTIP_TAG_APPROVAL_ALWAYS_ALLOW = "agent_approval_always_allow"

        // Tags for the controls rendered inside chat messages (see ChatAdapter).
        const val TOOLTIP_TAG_MESSAGE_RETRY = "agent_message_retry"
        const val TOOLTIP_TAG_MESSAGE_OPEN_SETTINGS = "agent_message_open_settings"
        const val TOOLTIP_TAG_SYSTEM_LOG = "agent_system_log"
        const val TOOLTIP_TAG_USER_MESSAGE_EXPAND = "agent_user_message_expand"
        const val TOOLTIP_TAG_MESSAGE_COPY = "agent_message_copy"
        /** Edit on a user message, and the composer's cancel-edit button. */
        const val TOOLTIP_TAG_MESSAGE_EDIT = "agent_message_edit"
        /** The "< 2/3 >" version switcher on a user message whose older prompt was edited. */
        const val TOOLTIP_TAG_MESSAGE_VERSIONS = "agent_message_versions"

        // Tags for the capability row under the chat input (see CapabilityTagRowController).
        const val TOOLTIP_TAG_CAPABILITY_BACKEND = "agent_capability_backend"
        const val TOOLTIP_TAG_CAPABILITY_WEB = "agent_capability_web"
        /** Every tool-source tag shares this one: MCP servers and plugins alike. */
        const val TOOLTIP_TAG_CAPABILITY_TOOLS = "agent_capability_tools"

        // Tags for the interactive controls on the AI Settings screen (see AiSettingsFragment).
        const val TOOLTIP_TAG_SETTINGS_BACK = "ai_settings_back"
        const val TOOLTIP_TAG_SETTINGS_BACKEND = "ai_settings_backend"
        const val TOOLTIP_TAG_SETTINGS_CUSTOM_INSTRUCTIONS = "ai_settings_custom_instructions"

        /** Id of the AI Assistant plugin this one absorbed; its data is adopted on first run. */
        private const val LEGACY_ASSISTANT_PLUGIN_ID = "com.itsaky.androidide.plugins.aiassistant"

        /** Preferences file holding the agent's settings, shared with the backend plugins. */
        private const val AGENT_SETTINGS = "AgentSettings"

        /** Set once [adoptAiAssistantData] has run, so it never re-copies superseded values. */
        private const val PREF_KEY_ADOPTED_LEGACY = "adopted_ai_assistant_data"

        @Volatile
        private var pluginContext: PluginContext? = null

        fun getContext(): PluginContext? = pluginContext
    }

    override fun initialize(context: PluginContext): Boolean {
        this.context = context
        pluginContext = context  // Store for ChatFragment access

        context.logger.info("AI Core Plugin initializing...")
        return true
    }

    override fun activate(): Boolean {
        // The router is published before anything else here: backend plugins load in parallel with
        // this one and register against it as soon as they see this plugin activate.
        val router = LlmInferenceServiceImpl(context.logger, context.androidContext)
        llmService = router
        SharedServices.register(LlmInferenceService::class.java, router)
        context.logger.info("AI Core Plugin: registered LlmInferenceService in SharedServices")

        registerToolSourceRegistry()
        preloadPromptConfig()
        CapabilityMonitor.onServicesPublished()

        PathGuard.setProjectRootProvider {
            try {
                context.services.get(IdeProjectService::class.java)
                    ?.getCurrentProject()?.rootDir?.absolutePath
            } catch (e: Exception) {
                context.logger.warn("Could not resolve project root from IdeProjectService", e)
                null
            }
        }

        // Migrate chat history and settings on first activation
        migrateDataIfNeeded()

        return true
    }

    /**
     * Publishes the tool registry so other plugins can contribute agent tools.
     *
     * Guarded against [Throwable] rather than [Exception]: on an IDE older than the release that
     * ships the contract the class is simply absent, and an uncaught [NoClassDefFoundError] here
     * would take the whole agent down instead of the one feature that needs it.
     */
    private fun registerToolSourceRegistry() {
        try {
            SharedServices.register(ToolSourceRegistry::class.java, ToolSourceRegistryImpl())
            context.logger.info("AI Core Plugin: registered ToolSourceRegistry in SharedServices")
        } catch (e: Throwable) {
            context.logger.warn(
                "AI Core Plugin: this IDE has no ToolSourceRegistry; plugin-contributed tools are off",
                e
            )
        }
    }

    /** Reads and validates the prompt config now, so the first chat turn does no disk I/O. */
    private fun preloadPromptConfig() {
        val source = AssetPromptConfigSource(context.androidContext.assets)
        sharedPromptConfig.reload(source, ::reportLoadedConfig) { error ->
            context.logger.error("AI Core Plugin: prompt config failed to load", error)
        }
    }

    /**
     * Logs that the config loaded, and any name typo its layouts would hit at render time.
     *
     * @param config the config just loaded.
     */
    private fun reportLoadedConfig(config: AgentPromptConfig) {
        context.logger.info("AI Core Plugin: loaded prompt config with ${config.rules.size} rule groups")
        val problems = PromptConfigChecks.problems(config, BuiltInToolHandlers.create(context))
        for (problem in problems) {
            context.logger.warn("AI Core Plugin: $problem; chat turns will fail")
        }
    }

    override fun deactivate(): Boolean {
        context.logger.info("AI Core Plugin deactivating...")

        sharedPromptConfig.clear()

        // Backends belong to their own plugins; dropping the service drops the whole registry, and
        // each backend plugin unregisters itself on its own deactivation.
        SharedServices.unregister(LlmInferenceService::class.java)

        // Same guard as the registration: an IDE without the contract must not fail deactivation.
        try {
            SharedServices.unregister(ToolSourceRegistry::class.java)
        } catch (e: Throwable) {
            context.logger.debug("AI Core Plugin: no ToolSourceRegistry to unregister")
        }

        // Contributed tools die with the registry that carried them; a provider that is still
        // installed re-registers from its own lifecycle listener when this plugin comes back.
        ToolSourceStore.shared.clear()

        PathGuard.setProjectRootProvider(null)
        return true
    }

    override fun dispose() {
        context.logger.info("AI Core Plugin disposing...")

        // Freeing backend resources (native models, HTTP scopes) is each backend plugin's own
        // dispose(); this only stops whatever this plugin still has in flight.
        llmService?.cancelGeneration()

        // The chat ViewModel is plugin-scoped, not fragment-scoped, so this is what ends a run
        // that outlived its fragment; clearing it persists the transcript first.
        ChatViewModelStore.clear()

        PathGuard.setProjectRootProvider(null)
        pluginContext = null
        llmService = null
    }

    // Register Agent tab
    override fun getEditorTabs(): List<TabItem> {
        return listOf(
            TabItem(
                id = "agent_chat",
                title = "Agent",
                order = 100,
                fragmentFactory = { ChatFragment() },
                isEnabled = true,
                isVisible = true,
                tooltipTag = TOOLTIP_TAG_TAB
            )
        )
    }

    override fun getMainMenuItems(): List<MenuItem> = emptyList()

    // --- SettingsExtension: the Agent row in Preferences -> Configuration ---

    /**
     * One row, opening the same [AiSettingsFragment] the Agent chat's own shortcuts open. The host
     * calls this every time Preferences is built, so it stays cheap and free of side effects.
     */
    override fun getSettingsEntries(): List<PluginSettingsEntry> = listOf(
        PluginSettingsEntry(
            id = "agent_settings",
            title = string(R.string.pref_agent_title, "Agent"),
            summary = string(R.string.pref_agent_summary, "AI backend, model and API key"),
            fragmentClassName = AiSettingsFragment::class.java.name
        )
    )

    /**
     * Resolve [resId] against this plugin's own resources — [PluginContext.androidContext] is
     * plugin-scoped, so the plugin's strings.xml applies.
     *
     * @param fallback returned when the context is missing or the lookup fails; the host may build
     *   Preferences either side of a lifecycle edge and must never see an exception from here
     */
    private fun string(resId: Int, fallback: String): String =
        try {
            pluginContext?.androidContext?.getString(resId) ?: fallback
        } catch (e: Resources.NotFoundException) {
            pluginContext?.logger?.warn("AiCorePlugin: settings row string $resId missing", e)
            fallback
        }

    // --- DocumentationExtension: three-tier in-IDE help for the Agent tab ---

    /**
     * Three-tier in-IDE help: `summary` is Tier 1 (long-press one-liner), `detail` is Tier 2 (HTML
     * behind "See More") and `buttons[].uri` is Tier 3 (the offline page under assets/docs/).
     * @return the strict `plugin_<pluginId>` category the host registers and resolves under.
     */
    override fun getTooltipCategory(): String = TOOLTIP_CATEGORY

    override fun getTooltipEntries(): List<PluginTooltipEntry> = listOf(
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_TAB,
            summary = "AI Agent: chat with a model that can read, search and edit your project.",
            detail = """
                <p>The <b>Agent</b> tab opens a chat assistant backed by the
                <b>AI Core</b> plugin. It can answer questions and run an
                agentic tool-loop over your project.</p>
                <p>The model itself comes from a separate backend plugin. Install
                one from the Plugin Manager, then pick it and configure it under
                <b>Preferences &rarr; Configuration &rarr; Agent</b> — a backend
                may run on the device or send requests to a network service, and
                says which on its own settings panel.</p>
                <p>File-editing tools are confined to the current project and
                ask for approval before writing.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(
                    description = "AI Core Agent guide",
                    uri = "index.html",  // resolves to plugin/<id>/index.html
                    order = 0
                )
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_TITLE,
            summary = "The chat you are in — titled automatically from its first message until you rename it.",
            detail = """
                <p>The header names the conversation on screen, so switching
                chats from the sidebar says which one you landed in.</p>
                <p>When you send the first message in a new chat, the AI backend
                writes a short title for it before replying; a spinner shows
                beside "New chat" while it does.
                <b>Rename</b> on its row in the sidebar gives it a name of your
                own, and emptying that name goes back to the automatic title.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CONTEXT_FILES,
            summary = "Attach project files so the agent sees their contents with your next message.",
            detail = """
                <p>Opens a picker rooted at the <b>currently open project</b>; you
                can browse subfolders but not above the project root, and the
                picker won't open at all when no project is open.</p>
                <p>Tap files to select them, <b>Toggle All</b> to select every file
                in the folder you're viewing, then <b>Add Selected</b>. Attached
                files appear as chips above the prompt — remove a chip to drop the
                file again.</p>
                <p>Contents are sent with your message, so on the Gemini backend
                they leave the device.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_INPUT,
            summary = "Type your request here — questions, or instructions to change the project.",
            detail = """
                <p>Ask a question ("what does this class do?") or give an
                instruction ("add a Room dependency"). Plain read-only requests
                such as <i>open</i>, <i>read</i>, <i>list</i> and <i>search</i>
                are recognised directly and run without going through the model,
                so they work on every backend.</p>
                <p>Anything that writes to the project asks for your approval
                first, as does starting a Gradle sync or generating from a
                template.</p>
                <p>The field scrolls on its own once the prompt outgrows it, and
                with a hardware keyboard attached <b>Shift+Enter</b> sends while
                <b>Enter</b> starts a new line.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_SEND,
            summary = "Send the prompt — turns into Stop while the agent is working.",
            detail = """
                <p>Sends your message to the selected backend. It stays disabled
                until you type something.</p>
                <p>While the agent is thinking or running tools this same button
                becomes <b>Stop</b>: tapping it cancels the current turn, ends any
                in-progress reply and discards the remaining tool steps.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_MENU,
            summary = "Opens the sidebar: a new chat, every chat in this project, and Settings.",
            detail = """
                <p>Slides a panel in over the conversation. It has three parts,
                and only the middle one scrolls:</p>
                <ul>
                  <li>The <b>+</b> button, at the top — opens a menu with
                      <b>New chat</b>, which starts a fresh conversation and keeps
                      the one you were in in the list below, and <b>Import
                      chat</b>, which opens a chat exported earlier from a
                      <code>.txt</code> file.</li>
                  <li><b>Recent</b>, in the middle — every conversation you have
                      had in this project, newest first, loading more as you
                      scroll. Tap one to carry on where it stopped.</li>
                  <li><b>Clear this chat</b> and <b>Settings</b>, at the bottom.
                      Clearing empties the conversation you are in and keeps you
                      in it, without keeping a copy. Settings is a shortcut to the
                      same screen as <b>Preferences &rarr; Configuration &rarr;
                      Agent</b>.</li>
                </ul>
                <p>The button on the left of the panel's top row closes it again,
                as does tapping the dimmed chat beside it or pressing <b>Back</b>.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_FULL_SCREEN,
            summary = "Shows this chat over the whole screen, or returns to the editor from there.",
            detail = """
                <p>In the bottom sheet, opens the same chat on a screen of its own,
                so the conversation gets the height the editor, its toolbar and the
                tabs take up. It is the same conversation: a reply still being
                written carries on, and anything you send there is in the chat when
                you come back.</p>
                <p>On that screen the same button, or <b>Back</b>, returns you to the
                editor.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SIDEBAR_ADD,
            summary = "Start a chat: a new one, or one imported from a .txt file.",
            detail = """
                <p>Opens a menu with two ways to start a conversation:</p>
                <ul>
                  <li><b>New chat</b> — an empty conversation. The one you were
                      in is kept in <b>Recent</b> below.</li>
                  <li><b>Import chat</b> — reads a <code>.txt</code> file made
                      with <b>Export</b> and opens it as a new chat.</li>
                </ul>
                <p>Long-press either entry for more about it.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SIDEBAR_NEW_CHAT,
            summary = "Start a fresh conversation; the one you are in is kept in the list below.",
            detail = """
                <p>Opens an empty conversation and closes the sidebar, so the next
                thing you send starts a new thread with nothing behind it.</p>
                <p>Nothing is lost: the chat you were in keeps its transcript and
                moves into <b>Recent</b> below, named after its first message.
                Tap it there to go back to it.</p>
                <p>This is not <b>Clear this chat</b> at the bottom of the panel —
                that one empties the conversation you are in without keeping a
                copy of it.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SIDEBAR_CLEAR_CHAT,
            summary = "Empties the conversation you are in. No copy is kept — this cannot be undone.",
            detail = """
                <p>Throws away everything said in the current conversation and
                leaves you in it, empty. The agent forgets it too, so the next
                message starts from nothing. It asks you to confirm first, since
                there is nothing to undo it with.</p>
                <p><b>There is no copy.</b> If you might want the conversation
                back, use <b>New chat</b> at the top of the panel instead — that
                keeps this one in <b>Recent</b> and gives you a fresh thread.</p>
                <p>A run still in progress is stopped first.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SIDEBAR_SETTINGS,
            summary = "Choose the AI backend, pick a model and manage your API key.",
            detail = """
                <p>Opens the same screen as <b>Preferences &rarr; Configuration
                &rarr; Agent</b>, so there is one place these settings live.</p>
                <p>There you choose which installed backend plugin answers your
                messages, pick the model it uses, and enter or clear the API key a
                network backend needs. A backend says on its own panel whether it
                runs on the device or sends your prompts to a service.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_SESSIONS,
            summary = "Every chat you have had in this project — tap one to carry on with it.",
            detail = """
                <p>Chats belong to the project they were started in, so this list
                shows only the project you have open. Each row is named after its
                first message, or after whatever you renamed it to, and dated from
                when it began.</p>
                <p>Tapping a row makes it the conversation you are in and reloads
                it into the agent, so the next thing you send follows on from what
                was already said there — including after closing and reopening the
                IDE.</p>
                <p>The list holds the newest conversations to begin with and
                loads more as you scroll, so a project with a long history still
                opens at once.</p>
                <p>The <b>⋮</b> button on a row renames, exports or deletes that
                chat. Renaming it empty gives it its first message back as a name.
                Deleting cannot be undone, and deleting the last chat leaves you an
                empty one to carry on in.</p>
                <p><b>Long-press</b> a row to pick several at once: every row gets
                a checkbox, tapping a row ticks it rather than opening it, and the
                bin at the top of the panel removes everything ticked in one go.
                The <b>✕</b> beside it goes back to the ordinary list.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_EXPORT,
            summary = "Save this chat as a .txt file you choose the place for.",
            detail = """
                <p>Opens the system file picker with a file name taken from the
                chat's title. Pick a folder — on the device, or a cloud drive the
                picker offers — and the chat is written there as plain text.</p>
                <p>Every message is listed in order under a line naming who sent
                it: <b>USER</b>, <b>AGENT</b>, or <b>SYSTEM</b> and <b>TOOL</b> for
                the notices in between. Anyone can read it without extra tools,
                and <b>Import</b> reads it back as a chat.</p>
                <p>Cancelling the picker saves nothing. Export is dimmed for a
                chat with no messages yet, since there is nothing to save.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CHAT_IMPORT,
            summary = "Import a chat exported earlier, as a new chat in this project.",
            detail = """
                <p>In the <b>+</b> menu at the top of the sidebar, after
                <b>New chat</b>. It opens the system file picker. Choose a <code>.txt</code> file
                made with <b>Export</b> — on this device or another — and it is
                added to the top of <b>Recent</b> as a new chat and opened, with
                the same messages in the same order.</p>
                <p>It never changes a chat you already have: importing the same
                file twice gives you two chats.</p>
                <p>A file that was not exported from the Agent, or was edited so it
                no longer reads as one, is refused with a message and nothing is
                added. Cancelling the picker does nothing.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_APPROVAL_ACCEPT,
            summary = "Apply the change shown above to the file, exactly as written.",
            detail = """
                <p>Applies the proposed edit. The block above shows the change:
                lines marked <code>-</code> are removed and lines marked
                <code>+</code> are put in their place — read them before
                accepting, because the agent proposed them, not you.</p>
                <p>A very long snippet is cut so the dialog stays readable. When
                that happens the block says so and how much is hidden — and the
                hidden part is still written. <b>Decline</b> any edit whose whole
                change you cannot see.</p>
                <p>If the file is open in the editor the change goes into that
                buffer, so <b>Ctrl+Z undoes it</b> and any unsaved work you had is
                preserved. If it isn't open, the file is rewritten on disk.</p>
                <p>Approval is asked for <b>every single edit</b> — there is no
                "always allow" for editing, so one tap never grants access to the
                rest of your project.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_APPROVAL_CORRECT,
            summary = "Reject this attempt but tell the agent what to do instead, so it retries.",
            detail = """
                <p>Use this when the edit is close but not right — the correct
                change in the wrong place, or the right idea with a name you don't
                want. It opens a box for a one-line instruction such as
                <i>"keep the original method name, only change the return type"</i>.</p>
                <p>Nothing is written. Your instruction goes back to the agent as
                the reason this call failed, so it can try again with that
                guidance — which is cheaper than declining and re-typing your whole
                request.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_APPROVAL_CORRECTION_INPUT,
            summary = "Describe what to change about the proposed edit; the agent retries with this.",
            detail = """
                <p>Write a short instruction in plain language — one sentence is
                usually enough. It is handed to the agent verbatim as the reason
                this edit was rejected.</p>
                <p><b>Send</b> returns the instruction and closes the approval
                prompt; <b>Back</b> leaves the proposed change on screen so you can
                still accept or decline it. Sending an empty box simply tells the
                agent to revise the edit without saying how.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_APPROVAL_DECLINE,
            summary = "Refuse this action; nothing is written and the agent is told you said no.",
            detail = """
                <p>Rejects the action outright. No file is touched.</p>
                <p>The agent is told the user denied the call, so it will normally
                stop rather than retry the same thing. Prefer <b>Correct</b> if you
                want it to keep working on the task with different details.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_APPROVAL_RUN_NOW,
            summary = "Allow this one tool call to run now.",
            detail = """
                <p>Runs the tool once, with the arguments shown above. Values are
                shortened for readability, so a long path or snippet may be cut —
                the full value is what actually runs.</p>
                <p>You'll be asked again the next time this tool is used, unless
                you choose <b>Always Allow</b> where the dialog offers it.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_APPROVAL_RUN_COMMAND,
            summary = "Run this shell command once, exactly as shown above.",
            detail = """
                <p>Runs the command in a Terminal session, in the project folder
                unless a working directory is named above it. The command is shown
                in full, never shortened: what you read is what runs. Invisible or
                control characters are shown as <code>&lt;U+XXXX&gt;</code> codes, and
                a long run of blank lines as a count such as <code>[200 blank lines]</code>,
                so neither can hide part of it.</p>
                <p>A shell command can change or delete any file in your project,
                so read it before you tap. You'll be asked again for every command;
                there is no <b>Always Allow</b> for the shell.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_APPROVAL_ALWAYS_ALLOW,
            summary = "Stop asking about this tool for the rest of this chat.",
            detail = """
                <p>Approves this tool for the rest of this chat, so the agent can use
                it again without prompting. The grant does not depend on the
                arguments. It is forgotten when you start a new chat, open another
                one or clear this one, and when the IDE closes.</p>
                <p>For a tool from another plugin, the button appears only when
                that plugin says the tool only reads. Code on the Go cannot check
                that, and after one tap the agent can call the tool with any
                arguments. If the plugin changes the tool's description or inputs, or
                stops listing it, you are asked again. A tool from another plugin that may change
                something asks every time.</p>
                <p>It is deliberately unavailable for file edits: those are
                re-confirmed every time, with the change on screen.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_MESSAGE_RETRY,
            summary = "Run your last request again after a failed reply or a step you declined.",
            detail = """
                <p>Appears on a step of your last prompt that failed — a dropped
                network request, an empty or garbled reply from the model, a model
                that wasn't loaded, a turn you stopped, or a tool call you declined.
                A tool that errors on its own offers none: the agent carries on past
                it.</p>
                <p><b>Retry</b> re-sends your last prompt with the same attached
                context files, from the conversation as it stood before that
                attempt: the failed turn is dropped rather than left for the model
                to read. That is why a declined tool asks for approval again
                instead of the agent simply reporting that it was declined.</p>
                <p>If it keeps failing, check the backend and model under
                <b>Preferences &rarr; Configuration &rarr; Agent</b>.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_MESSAGE_OPEN_SETTINGS,
            summary = "Jump to the Agent settings to fix the problem this message reports.",
            detail = """
                <p>Shown when the agent could not run because no backend is
                installed, or the selected one is not finished being set up.</p>
                <p>Opens the <b>Agent</b> settings screen — the same one under
                <b>Preferences &rarr; Configuration &rarr; Agent</b> — so you can
                choose a backend and complete whatever it asks for, then return
                and send your message again.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SYSTEM_LOG,
            summary = "Collapsed system log — tap to expand the agent's internal steps.",
            detail = """
                <p>System entries record what the agent did behind the scenes: the
                tools it ran, the files it touched and any errors the backend
                reported.</p>
                <p>They stay collapsed to keep the conversation readable — tap the
                header to expand or collapse one. They are part of the saved
                session, not messages sent to the model.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_USER_MESSAGE_EXPAND,
            summary = "Show the rest of your message, or fold it back to four lines.",
            detail = """
                <p>A message of yours longer than four lines is shown folded, so a
                long prompt doesn't push the agent's reply off screen.</p>
                <p>The arrow points down while folded: tap it to show the whole
                message. It points up once expanded: tap it again to fold it. The
                whole message is always sent to the model, folded or not.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_MESSAGE_COPY,
            summary = "Copy this message's text to the clipboard.",
            detail = """
                <p>Copies the whole message, including any lines folded out of
                view, so you can paste it into a file or send it again.</p>
                <p>On your own messages, <b>Edit</b> sits beside it.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_MESSAGE_EDIT,
            summary = "Edit this message and run the agent again from there.",
            detail = """
                <p><b>Edit</b> puts the message back in the message box, with the
                files that were attached to it. Change it and tap <b>Send</b>, or
                tap <b>&times;</b> to cancel and leave the chat as it was.</p>
                <p>On your <b>latest</b> message, sending replaces it: the original
                and everything the agent did after it are removed.</p>
                <p>On an <b>earlier</b> message, sending starts a new version of the
                chat from that point. The original is kept, and
                <b>&lsaquo; 2/2 &rsaquo;</b> under the message switches between
                them. The agent only sees the messages above the one you edited.</p>
                <p><b>Changes the agent already made to your files are not
                undone.</b> Check them, or ask the agent to revert them.</p>
                <p>Not available while the agent is working or waiting for your
                approval: stop it first.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_MESSAGE_VERSIONS,
            summary = "Switch between the versions of this message.",
            detail = """
                <p>This message was edited, so the chat has more than one version
                from here on. <b>&lsaquo;</b> and <b>&rsaquo;</b> show the other
                versions; <b>2/3</b> says which one you are looking at.</p>
                <p>Each version is its own conversation: the agent remembers only
                the version on screen, never what was said in the others.</p>
                <p><b>Files are not switched.</b> Changes the agent made to your
                project in one version stay when you show another.</p>
                <p>Not available while the agent is working or waiting for your
                approval: stop it first.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CAPABILITY_BACKEND,
            summary = "The backend and model that will answer your next message.",
            detail = """
                <p>Names the AI backend selected under <b>Preferences &rarr;
                Configuration &rarr; Agent</b>, and the model it will use when the
                backend reports one.</p>
                <p>It turns red when that backend is not ready — no API key, no
                model chosen, or its plugin uninstalled — so you can fix it before
                sending anything. Tap it for the details and a shortcut to the
                settings.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CAPABILITY_WEB,
            summary = "Whether the device is online, which network backends and MCP servers need.",
            detail = """
                <p>Shows <b>Web</b> while the device has a working internet
                connection, and <b>Offline</b>, in red, while it does not.</p>
                <p>A backend that runs on the device keeps working offline. A
                network backend and every MCP server cannot be reached until the
                connection comes back.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_CAPABILITY_TOOLS,
            summary = "Extra tools the agent can use, from an MCP server or another plugin.",
            detail = """
                <p>Each MCP server you configured, and each plugin that adds tools
                to the agent, gets its own tag. Tap one to see where it comes from
                and how many tools it offers.</p>
                <p>A red tag is set up but not working right now — a server that
                cannot be reached, say — and the details say why. It clears by
                itself once the server answers again. A tag disappears when you
                switch the server or plugin off.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0)
            )
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SETTINGS_BACK,
            summary = "Closes AI Settings.",
            detail = """
                Your backend choice and custom instructions are saved when you leave, and the
                Agent uses them the next time you send a message. API keys and server addresses
                are saved only when you tap their <b>Save</b> buttons, so save them before you
                leave.
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(
                    description = "Learn more",
                    uri = "i/ai-top.html",
                    order = 0,
                    directPath = true,
                ),
            ),
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SETTINGS_BACKEND,
            summary = "Choose which installed backend powers the Agent.",
            detail = """
                Each backend is a separate add-on, and the settings below change to match
                the one you choose.<ul><li>AI Agent Local runs a model on this device and
                works offline.</li><li>AI Agent Claude, AI Agent Gemini, and AI Agent
                OpenAI need an internet connection for every message.</li><li>Claude and
                OpenAI charge for use.</li></ul>If the list is empty, no backend is
                installed. In the Add-ons Manager, install and enable at least one AI Agent
                add-on.
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(
                    description = "Learn about local models",
                    uri = "i/ai-local.html",
                    order = 0,
                    directPath = true,
                ),
                PluginTooltipButton(
                    description = "Learn about online models",
                    uri = "i/ai-online.html",
                    order = 1,
                    directPath = true,
                ),
            ),
        ),
        PluginTooltipEntry(
            tag = TOOLTIP_TAG_SETTINGS_CUSTOM_INSTRUCTIONS,
            summary = "Instructions the Agent follows in every chat.",
            detail = """
                <p>Write what you would otherwise type into every request, such as
                <i>explain things simply</i> or <i>answer in Spanish</i>. The Agent follows
                them in every chat, whichever backend you use. Leave the box empty to stop.</p>
                <p>They change how the Agent answers, not what it may do: it still asks before
                it changes your project. Long instructions leave an on-device model less room
                for the conversation.</p>
                <p>They are saved when you leave this screen and apply from your next
                message.</p>
            """.trimIndent(),
            buttons = listOf(
                PluginTooltipButton(description = "AI Core Agent guide", uri = "index.html", order = 0),
            ),
        ),
    )

    /** Subdirectory under src/main/assets/ holding the Tier 3 offline docs. */
    override fun getTier3DocsAssetPath(): String = "docs"

    private fun migrateDataIfNeeded() {
        adoptAiAssistantData()
        migrateSettings()
    }

    /**
     * Takes over the settings of the AI Assistant plugin this one absorbed.
     *
     * Both halves used to ship separately, and everything the user configured — API key, model
     * path — was namespaced to *that* plugin's id. Without this, upgrading looks exactly like a
     * factory reset. Conversations need no migration: `ChatStorageManager` keeps them in an
     * app-level preferences file whose name did not change with the plugin id.
     *
     * Copies rather than moves, so a user who reinstalls the old plugin still finds its data, and
     * runs at most once: anything already present here wins, since it is newer by definition.
     */
    private fun adoptAiAssistantData() {
        try {
            val prefs = context.getPluginSharedPreferences(AGENT_SETTINGS)
            if (prefs.getBoolean(PREF_KEY_ADOPTED_LEGACY, false)) return

            adoptLegacySettings(prefs)

            prefs.edit().putBoolean(PREF_KEY_ADOPTED_LEGACY, true).apply()
        } catch (e: Exception) {
            // Never fatal: a user with no prior install has nothing to adopt, and one whose
            // adoption fails can re-enter their settings — but must still get a working plugin.
            context.logger.error("Could not adopt AI Assistant data", e)
        }
    }

    /**
     * Copies the old plugin's settings across.
     *
     * Reached through [PluginContext.getAppSharedPreferences] with the host's own naming scheme,
     * `plugin_<pluginId>_<name>`, because per-plugin preferences are one shared store partitioned
     * by name — there is no API for reading another plugin's partition directly.
     *
     * The Gemini key travels as ciphertext and stays readable: it is encrypted under a Keystore
     * alias, and every plugin runs in the host's process and UID, so the alias still resolves.
     */
    private fun adoptLegacySettings(prefs: android.content.SharedPreferences) {
        val legacy = context.getAppSharedPreferences(
            "plugin_${LEGACY_ASSISTANT_PLUGIN_ID}_$AGENT_SETTINGS"
        ) ?: return

        val entries = legacy.all
        if (entries.isEmpty()) return

        val editor = prefs.edit()
        var adopted = 0
        for ((key, value) in entries) {
            // Anything already set here was chosen after the merge, so it must not be overwritten.
            if (prefs.contains(key)) continue
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Long -> editor.putLong(key, value)
                is Int -> editor.putInt(key, value)
                is Float -> editor.putFloat(key, value)
                // No other type is written by this plugin or its backends; skip rather than guess.
                else -> continue
            }
            adopted++
        }
        editor.apply()
        context.logger.info("Adopted $adopted AI Assistant settings")
    }

    private fun migrateSettings() {
        try {
            val appPrefs = context.getAppSharedPreferences("LlamaPrefs")
            if (appPrefs == null) {
                context.logger.info("App preferences not found, skipping settings migration")
                return
            }

            val pluginPrefs = context.getPluginSharedPreferences("AgentSettings")

            val PREF_KEY_AI_BACKEND = "ai_backend_preference"

            // Only the router's own choice. Each backend adopts its keys from this file itself,
            // so nothing here depends on which plugin activates first.
            if (pluginPrefs.contains(PREF_KEY_AI_BACKEND)) {
                context.logger.info("Settings already migrated")
                return
            }

            val backend = appPrefs.getString(PREF_KEY_AI_BACKEND, null)
            if (backend != null) {
                pluginPrefs.edit().putString(PREF_KEY_AI_BACKEND, backend).apply()
                context.logger.info("Migrated backend preference from app to plugin")
            }
        } catch (e: Exception) {
            context.logger.error("Failed to migrate settings", e)
        }
    }
}
