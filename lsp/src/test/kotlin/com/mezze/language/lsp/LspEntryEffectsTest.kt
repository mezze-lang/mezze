package com.mezze.language.lsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.launch.LSPLauncher
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The editor holds an app's DECLARED entry to the rule `mez check` holds it to: whatever `[[app]] entry = "…"`
 * names must handle every effect it performs. The error is at the entry's name, in the file the app's `path`
 * names, with the performers for each effect; another app's entry is judged in its own file, and a module no app
 * runs — its functions free to leave their effects to their callers — says nothing.
 */
class LspEntryEffectsTest {

    @TempDir lateinit var tempDir: Path

    private lateinit var server: LanguageServer
    private lateinit var executor: java.util.concurrent.ExecutorService
    private lateinit var sIn: PipedInputStream
    private lateinit var sOut: PipedOutputStream
    private val client = CaptureClient()

    @BeforeEach
    fun setUp() {
        val pipeBuf = 1 shl 20
        val cOut = PipedOutputStream()
        sIn = PipedInputStream(cOut, pipeBuf)
        sOut = PipedOutputStream()
        val cIn = PipedInputStream(sOut, pipeBuf)
        executor = Executors.newSingleThreadExecutor { r -> Thread(r, "lsp-entry-server").apply { isDaemon = true } }
        executor.submit { try { startServer(sIn, sOut, "entry-test") } catch (_: Throwable) {} }
        val launcher: Launcher<LanguageServer> = LSPLauncher.createClientLauncher(client, cIn, cOut)
        server = launcher.remoteProxy
        launcher.startListening()
    }

    @AfterEach
    fun tearDown() {
        try { server.shutdown().get(2, TimeUnit.SECONDS) } catch (_: Throwable) {}
        // No `exit`: the server is in-process, and `exit` ends the process.
        try { sIn.close() } catch (_: Throwable) {}
        try { sOut.close() } catch (_: Throwable) {}
        executor.shutdownNow()
    }

    private val audit = """
        effect Audit where {
          record: { msg: Str } -> {} <Audit>
        }

        impl Audit for Silent where {
          record = { msg } -> {}
        }
    """.trimIndent()

    private val app = """
        use audit::{ Audit }

        let helper = {} -> Audit.record { msg = "x" }

        pub let start = {} -> helper {}
    """.trimIndent()

    private val other = """
        use std::effects::log::{ Console, println }

        pub let main = {} -> perform Console in println { msg = "ok" }
    """.trimIndent()

    private val lib = """
        use std::effects::log::{ println }

        pub let shout = {} -> println { msg = "lib" }
    """.trimIndent()

    private lateinit var ws: Path

    private fun uri(name: String): String = ws.resolve("src/$name").toUri().toString()

    private fun open(files: List<Pair<String, String>>) {
        ws = tempDir.resolve("proj").also { it.toFile().mkdirs() }
        ws.resolve("Mezze.toml").toFile().writeText("""
            [package]
            name = "proj"
            version = "0.0.1"

            [[app]]
            name = "a"
            path = "src/app.mz"
            entry = "start"

            [[app]]
            name = "b"
            path = "src/other.mz"
            entry = "main"
        """.trimIndent())
        for ((name, content) in files) ws.resolve("src/$name").toFile().apply { parentFile.mkdirs() }.writeText(content + "\n")
        server.initialize(InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(ws.toUri().toString(), "proj"))
        }).get(30, TimeUnit.SECONDS)
        server.initialized(InitializedParams())
        for ((name, content) in files) {
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri(name), "mezze", 1, content + "\n")))
        }
    }

    @Test
    fun `an entry that leaves an effect is an error at its name, and only the entry is`() {
        open(listOf("audit.mz" to audit, "app.mz" to app, "other.mz" to other, "lib.mz" to lib))

        val appErrors = client.awaitDiagnostics(uri("app.mz"), 30_000)!!.diagnostics.filter { it.severity == DiagnosticSeverity.Error }
        val d = appErrors.single()
        assertEquals("V0514", d.code.left, d.toString())
        assertTrue(d.message.startsWith("Entry 'start' leaves Audit unhandled"), d.message)
        assertTrue("`Silent` (from `audit`)" in d.message, "the performers for it: ${d.message}")
        // `pub let start` is line 4 (0-based), the name at characters 8..13.
        assertEquals(Range(Position(4, 8), Position(4, 13)), d.range)

        // The other app's entry handles everything; the library's function may leave Log to its caller.
        for (name in listOf("other.mz", "lib.mz", "audit.mz")) {
            val errors = client.awaitDiagnostics(uri(name), 30_000)!!.diagnostics.filter { it.severity == DiagnosticSeverity.Error }
            assertEquals(emptyList<String>(), errors.map { it.message }, name)
        }
    }

    @Test
    fun `handling the effect clears the error`() {
        open(listOf("audit.mz" to audit, "app.mz" to app, "other.mz" to other))
        assertEquals(1, client.awaitDiagnostics(uri("app.mz"), 30_000)!!.diagnostics.count { it.code?.left == "V0514" })

        val fixed = app.replace("use audit::{ Audit }", "use audit::{ Audit, Silent }")
            .replace("pub let start = {} -> helper {}", "pub let start = {} -> perform Silent in helper {}")
        client.diagnostics.clear()
        server.textDocumentService.didChange(DidChangeTextDocumentParams(
            VersionedTextDocumentIdentifier(uri("app.mz"), 2), listOf(TextDocumentContentChangeEvent(fixed + "\n"))))
        val after = client.awaitDiagnostics(uri("app.mz"), 30_000)!!.diagnostics
        assertEquals(emptyList<String>(), after.filter { it.severity == DiagnosticSeverity.Error }.map { it.message })
    }

    private inner class CaptureClient : LanguageClient {
        val diagnostics = ConcurrentLinkedQueue<PublishDiagnosticsParams>()
        override fun telemetryEvent(o: Any?) {}
        override fun publishDiagnostics(p: PublishDiagnosticsParams) { diagnostics.add(p) }
        override fun showMessage(p: MessageParams) {}
        override fun showMessageRequest(p: ShowMessageRequestParams): CompletableFuture<MessageActionItem?> = CompletableFuture.completedFuture(null)
        override fun logMessage(p: MessageParams) {}

        fun awaitDiagnostics(uri: String, timeoutMs: Long): PublishDiagnosticsParams? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                diagnostics.lastOrNull { it.uri == uri }?.let { return it }
                Thread.sleep(50)
            }
            return null
        }
    }
}
