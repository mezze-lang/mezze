package com.mezze.language.lsp

import org.eclipse.lsp4j.launch.LSPLauncher
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors

// The server's one entry point is `mez lsp` (cli Main), which also gives each
// project the store its configuration names (ActiveConfig.installPerProjectStore).
// This module had a second `main` of its own (and a fat jar for it) that nothing
// built or shipped, and that skipped that setup; it was removed.

/**
 * Start the language server with the given input/output streams.
 *
 * [version] is reported back to the editor via `initialize`'s ServerInfo.
 * Callers from the CLI pass `BuildInfo.VERSION` so it matches
 * `mez --version`; tests default to "dev".
 */
fun startServer(input: InputStream, output: OutputStream, version: String = "dev", log: ServerLog? = null) {
    // Register the SQLite-backed store opener so PrecompiledStdlib can
    // hydrate from `stdlib.sqlite` without reflection. See CLI Main for
    // the full rationale (#168). Safe to call repeatedly when the LSP is
    // launched via `mez lsp` (CLI Main already registered).
    if (com.mezze.language.store.MezzeStoreOpener.current() == null) {
        com.mezze.language.store.MezzeStoreOpener.register { file ->
            com.mezze.language.codebase.SQLiteMezzeStore.readOnly(file)
        }
    }

    // Echo version + git sha to stderr at boot. Useful when an editor
    // (Cursor / VS Code / Neovim) doesn't surface the LSP-channel
    // logInfo() messages prominently — stderr typically lands in the
    // editor's "Output" panel under the LSP server name.
    System.err.println("[mezze-lsp] booting $version" + (log?.let { ", log: ${it.file}" } ?: ""))
    val server = MezzeLanguageServer(version)
    server.serverLog = log

    val executor = Executors.newCachedThreadPool { runnable ->
        // A large stack, as the CLI's: checking recurses once per level of an expression.
        Thread(null, runnable, "mezze-lsp-worker", 1L shl 28).apply {
            isDaemon = true
        }
    }

    val launcher = LSPLauncher.createServerLauncher(
        server,
        input,
        output,
        executor,
        // With a log, every message passes through it: requests in flight and the last few are what a crash report shows.
        log?.let { l ->
            java.util.function.Function<org.eclipse.lsp4j.jsonrpc.MessageConsumer, org.eclipse.lsp4j.jsonrpc.MessageConsumer> { next ->
                org.eclipse.lsp4j.jsonrpc.MessageConsumer { msg -> l.observe(msg); next.consume(msg) }
            }
        }
    )

    val client = launcher.remoteProxy
    server.connect(client)

    // Start listening
    try {
        launcher.startListening().get()
    } catch (t: Throwable) {
        log?.crash("the message loop ended with an error", Thread.currentThread(), t)
        throw t
    } finally {
        log?.shutdown("message loop ended")
    }
}
