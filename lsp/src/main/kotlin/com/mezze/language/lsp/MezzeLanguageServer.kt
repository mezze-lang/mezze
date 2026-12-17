package com.mezze.language.lsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.*
import java.util.concurrent.CompletableFuture

/**
 * The main Mezze Language Server implementation.
 *
 * This server provides IDE features for the Mezze language:
 * - Diagnostics (parse errors, type errors)
 * - Hover (show types on hover)
 * - Go to definition
 * - Find references
 * - Code completion
 * - Document symbols
 */
class MezzeLanguageServer(
    /**
     * Version reported in [ServerInfo] during `initialize`. The CLI
     * passes its `BuildInfo.VERSION` so editor-visible version matches
     * `mez --version`. Falls back to "dev" when launched directly
     * without going through the CLI.
     */
    private val serverVersion: String = "dev"
) : LanguageServer, LanguageClientAware {

    private lateinit var client: LanguageClient
    private val textDocumentService = MezzeTextDocumentService(this)
    private val workspaceService = MezzeWorkspaceService(this)
    private var workspaceRoot: String? = null

    /**
     * Connect to the language client.
     */
    override fun connect(client: LanguageClient) {
        this.client = client
        textDocumentService.connect(client)
        workspaceService.connect(client)
    }

    /**
     * Get the connected client.
     */
    fun getClient(): LanguageClient = client

    /**
     * Get the workspace root path.
     */
    fun getWorkspaceRoot(): String? = workspaceRoot

    /**
     * Initialize the server with client capabilities.
     */
    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        // Store workspace root (prefer workspaceFolders, fallback to deprecated rootUri/rootPath)
        @Suppress("DEPRECATION")
        workspaceRoot = params.workspaceFolders?.firstOrNull()?.uri?.let(::fileUriToPath)
            ?: params.rootUri?.let(::fileUriToPath)
            ?: params.rootPath

        // Mirror the CLI: set `mezze.project.root` so the typechecker's
        // import-resolver knows which dir to resolve `use foo::bar`
        // imports from. Without this, the LSP's checkParsedModule path
        // falls back to "." (the JVM cwd, usually the editor's launch
        // dir), which means no user modules resolve and prelude impl
        // lookups (NumAdd, NumMul, etc.) miss — the LSP then surfaces
        // bogus "Cannot use '*' with Int" errors that don't appear when
        // the same file is checked via `mez check`. See #233.
        if (workspaceRoot != null) {
            System.setProperty("mezze.project.root", workspaceRoot!!)
        }

        // Log initialization. Version goes first so it's easy to spot
        // when verifying which build the editor's running.
        logInfo("Mezze Language Server $serverVersion initializing...")
        logInfo("Workspace root: $workspaceRoot")

        // Define server capabilities
        val capabilities = ServerCapabilities().apply {
            // Text document sync: incremental — each change is a range and its new text (applyContentChanges)
            textDocumentSync = Either.forLeft(TextDocumentSyncKind.Incremental)

            // Hover support
            hoverProvider = Either.forLeft(true)

            // Completion support
            completionProvider = CompletionOptions().apply {
                triggerCharacters = listOf(".", ":", "{", "<")
                resolveProvider = true
            }

            // Go to definition
            definitionProvider = Either.forLeft(true)

            // Find references
            referencesProvider = Either.forLeft(true)

            // Document highlight (cursor-on-symbol same-file occurrence highlight)
            documentHighlightProvider = Either.forLeft(true)

            // Linked editing (rename-as-you-type: edit all same-scope occurrences
            // of the symbol under the cursor together, no explicit rename command)
            linkedEditingRangeProvider = Either.forLeft(true)

            // Call hierarchy (incoming + outgoing call exploration via the v7 edges table)
            callHierarchyProvider = Either.forLeft(true)

            // Selection range (smart "expand selection" — nested ranges from innermost out)
            selectionRangeProvider = Either.forLeft(true)

            // Type hierarchy (ability ↔ impl exploration)
            typeHierarchyProvider = Either.forLeft(true)

            // Document symbols (outline)
            documentSymbolProvider = Either.forLeft(true)

            // Code lens: "N implementations" over ability/type decls,
            // "N references" over top-level functions. resolveProvider = true
            // so the counts are computed lazily in codeLensResolve.
            codeLensProvider = CodeLensOptions().apply { resolveProvider = true }

            // Workspace symbols
            workspaceSymbolProvider = Either.forLeft(true)

            // Code actions (quick fixes)
            // Advertise the specific code-action kinds we emit so editors
            // can surface them under "Refactor…" submenus and respect the
            // `Only` filter from the client. QuickFix is wired by the
            // FixHint pipeline; the Refactor.* kinds come from the new
            // refactoring code actions (Extract to let, Inline, etc.).
            codeActionProvider = Either.forRight(CodeActionOptions(listOf(
                CodeActionKind.QuickFix,
                CodeActionKind.RefactorExtract,
                CodeActionKind.RefactorInline,
                CodeActionKind.RefactorRewrite,
                CodeActionKind.SourceOrganizeImports,
            )))

            // Signature help
            signatureHelpProvider = SignatureHelpOptions().apply {
                triggerCharacters = listOf("{", ",")
            }

            // Document formatting
            documentFormattingProvider = Either.forLeft(true)

            // Folding ranges
            foldingRangeProvider = Either.forLeft(true)

            // Inlay hints (types on pipes, chains, let bindings)
            inlayHintProvider = Either.forLeft(true)

            // Rename support — RenameOptions(prepareProvider = true) tells the
            // client to first call textDocument/prepareRename to validate /
            // gate the rename UI per cursor position. We answer it with the
            // identifier range, or null on a keyword.
            renameProvider = Either.forRight(RenameOptions().apply { prepareProvider = true })

            // Go to Type Definition + Go to Implementation. The former jumps
            // to the *type* a value has; the latter jumps to the impl(s) of
            // an ability method. Both reuse the typed AST and parsed module
            // we already keep per-document.
            typeDefinitionProvider = Either.forLeft(true)
            implementationProvider = Either.forLeft(true)

            // Document links — makes `use foo::bar` import paths clickable.
            documentLinkProvider = DocumentLinkOptions(false)

            // Range formatting — same engine as full-file formatting, just
            // restricted to the selected text. Mezze's formatter works at the
            // module level so we widen to whole-file in practice; clients
            // tolerate that.
            documentRangeFormattingProvider = Either.forLeft(true)

            // On-type formatting — fires when the user types `}`. Re-runs
            // the formatter on the whole file. Required by lsp4j: first-char
            // must be set; we leave `moreTriggerCharacter` empty so only `}`
            // triggers. `}` re-flows a just-closed block; `\n` re-flows on
            // Enter — but only when the whole file still parses (the handler
            // bails on a mid-edit parse failure), so an incomplete line being
            // typed doesn't cause a jumpy reformat.
            documentOnTypeFormattingProvider = DocumentOnTypeFormattingOptions("}", listOf("\n"))

            // Semantic tokens (syntax highlighting)
            // Token types and modifiers are defined by the LSP spec:
            // https://microsoft.github.io/language-server-protocol/specifications/lsp/3.17/specification/#semanticTokenTypes
            semanticTokensProvider = SemanticTokensWithRegistrationOptions().apply {
                legend = SemanticTokensLegend(
                    listOf(
                        SemanticTokenTypes.Keyword,        // 0
                        SemanticTokenTypes.Function,       // 1
                        SemanticTokenTypes.Variable,       // 2
                        SemanticTokenTypes.Type,           // 3
                        SemanticTokenTypes.String,         // 4
                        SemanticTokenTypes.Number,         // 5
                        SemanticTokenTypes.Comment,        // 6
                        SemanticTokenTypes.Operator,       // 7
                        SemanticTokenTypes.Property,       // 8
                        SemanticTokenTypes.Parameter,      // 9
                        SemanticTokenTypes.EnumMember,     // 10 — variant constructors
                        SemanticTokenTypes.Namespace,      // 11 — module qualifiers (std::int::…)
                        SemanticTokenTypes.Method,         // 12 — ability-method calls
                        SemanticTokenTypes.Struct          // 13 — record/type names (future)
                    ),
                    listOf(
                        SemanticTokenModifiers.Declaration,
                        SemanticTokenModifiers.Definition,
                        SemanticTokenModifiers.Readonly
                    )
                )
                full = Either.forLeft(true)
                // Viewport-only tokens — the editor requests just the visible
                // range on scroll instead of re-tokenizing the whole file.
                range = Either.forLeft(true)
            }

            // Workspace commands. Clients invoke via workspace/executeCommand.
            // Both wipe state and re-analyze; restart additionally flushes the
            // typechecker's process-global module cache and reloads stdlib.
            executeCommandProvider = ExecuteCommandOptions(
                listOf("mezze.clearCache", "mezze.restart")
            )
        }

        val serverInfo = ServerInfo("Mezze Language Server", serverVersion)

        // Open the project store now that workspaceRoot is known. The lsp4j
        // launcher calls connect() before initialize(), so the text doc
        // service couldn't open the store during connect — do it here.
        textDocumentService.initializeProjectStore()

        return CompletableFuture.completedFuture(
            InitializeResult(capabilities, serverInfo)
        )
    }

    /**
     * `$/setTrace` notification from the client.
     *
     * Default lsp4j 0.21.x impl throws UnsupportedOperationException — every
     * trace toggle would dump a stack trace into the client's log. We don't
     * differentiate trace levels (all logging is logInfo/logError), so make
     * this a quiet no-op.
     */
    override fun setTrace(params: SetTraceParams) {
        // intentionally empty
    }

    /**
     * Called after the client has received the initialize result.
     */
    override fun initialized(params: InitializedParams) {
        logInfo("Mezze Language Server initialized successfully")

        // Register for file watching
        val watchers = listOf(
            FileSystemWatcher(Either.forLeft("**/*.mz")),
            FileSystemWatcher(Either.forLeft("**/Mezze.toml"))
        )

        val registrationOptions = DidChangeWatchedFilesRegistrationOptions(watchers)
        val registration = Registration(
            "mezze-file-watcher",
            "workspace/didChangeWatchedFiles",
            registrationOptions
        )

        client.registerCapability(RegistrationParams(listOf(registration)))
    }

    /**
     * Shutdown the server.
     */
    override fun shutdown(): CompletableFuture<Any> {
        logInfo("Mezze Language Server shutting down...")
        textDocumentService.shutdown()
        return CompletableFuture.completedFuture(null)
    }

    /**
     * Exit the server process.
     */
    override fun exit() {
        logInfo("Mezze Language Server exiting")
        System.exit(0)
    }

    /**
     * Get the text document service.
     */
    override fun getTextDocumentService(): TextDocumentService = textDocumentService

    /**
     * Get the workspace service.
     */
    override fun getWorkspaceService(): WorkspaceService = workspaceService

    /**
     * Log an info message to the client.
     */
    /** This run's log on disk, when the server was started with one: every line sent to the editor is kept there too. */
    @Volatile var serverLog: ServerLog? = null

    fun logInfo(message: String) {
        if (::client.isInitialized) {
            client.logMessage(MessageParams(MessageType.Info, message))
        }
    }

    /**
     * Log a warning message to the client.
     */
    fun logWarning(message: String) {
        serverLog?.warn(message)
        if (::client.isInitialized) {
            client.logMessage(MessageParams(MessageType.Warning, message))
        }
    }

    /**
     * Log an error message to the client.
     */
    fun logError(message: String) {
        serverLog?.write("ERROR", message)
        if (::client.isInitialized) {
            client.logMessage(MessageParams(MessageType.Error, message))
        }
    }
}

/**
 * The file-system path a `file:` URI names. A URI is percent-encoded (`My%20Project`, `%C3%A9`) and may be
 * spelled `file:/p` or `file:///p`: stripping the `file://` prefix kept the escapes and, for `file:/p`, the scheme,
 * so a workspace folder with a space or a non-ASCII letter in its path was not found and nothing resolved.
 */
internal fun fileUriToPath(uri: String): String =
    try { java.nio.file.Paths.get(java.net.URI(uri)).toString() } catch (_: Exception) { uri.removePrefix("file://") }
