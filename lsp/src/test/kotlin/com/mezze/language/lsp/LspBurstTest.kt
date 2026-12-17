package com.mezze.language.lsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.launch.LSPLauncher
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Many documents changing at once — agents saving files in bursts, or writing
 * them on disk with the editor never told but by its file watcher. Every open
 * document's LAST published diagnostics must be what analyzing the final
 * sources gives, and a burst is analyzed once, not once per save.
 */
class LspBurstTest {

    @TempDir lateinit var tempDir: Path

    private lateinit var server: LanguageServer
    private lateinit var executor: java.util.concurrent.ExecutorService
    private lateinit var sIn: PipedInputStream
    private lateinit var sOut: PipedOutputStream
    private lateinit var cIn: PipedInputStream
    private lateinit var cOut: PipedOutputStream
    private val client = CaptureClient()

    @BeforeEach
    fun setUp() {
        val pipeBuf = 1 shl 20
        cOut = PipedOutputStream()
        sIn = PipedInputStream(cOut, pipeBuf)
        sOut = PipedOutputStream()
        cIn = PipedInputStream(sOut, pipeBuf)
        executor = Executors.newSingleThreadExecutor { r -> Thread(r, "lsp-burst-server").apply { isDaemon = true } }
        executor.submit { try { startServer(sIn, sOut, "burst-test") } catch (_: Throwable) {} }
        val launcher: Launcher<LanguageServer> = LSPLauncher.createClientLauncher(client, cIn, cOut)
        server = launcher.remoteProxy
        launcher.startListening()
    }

    @AfterEach
    fun tearDown() {
        try { server.shutdown().get(2, TimeUnit.SECONDS) } catch (_: Throwable) {}
        try { sIn.close() } catch (_: Throwable) {}
        try { sOut.close() } catch (_: Throwable) {}
        executor.shutdownNow()
    }

    // `f` returns `{}`: each importer's `main` is the app's declared entry (`{} -> {} <*>`) and returns what it does.
    private val good = "pub let f = {n: Int} -> if n > 0 then {} else {}\n"
    private val bad = "pub let f = {m: Int} -> if m > 0 then {} else {}\n"

    private fun project(): Path {
        val ws = tempDir.resolve("ws").also { it.toFile().mkdirs() }
        ws.resolve("Mezze.toml").toFile().writeText("""
            [package]
            name = "burst"
            version = "0.0.1"

            [[app]]
            name = "burst"
            path = "src/a.mz"
            entry = "main"
        """.trimIndent() + "\n")
        val src = ws.resolve("src").also { it.toFile().mkdirs() }
        src.resolve("lib.mz").toFile().writeText(good)
        for (d in listOf("a", "b", "c")) src.resolve("$d.mz").toFile().writeText("use lib\n\nlet main = {} -> lib::f { n = 1 }\n")
        server.initialize(InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(ws.toUri().toString(), "test"))
        }).get(10, TimeUnit.SECONDS)
        server.initialized(InitializedParams())
        return ws
    }

    private fun open(path: Path): String {
        val uri = path.toUri().toString()
        server.textDocumentService.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "mezze", 1, path.toFile().readText())))
        return uri
    }

    /** An agent's write: beside, then renamed over — and the editor's file watcher says so. */
    private fun agentWrite(file: Path, text: String) {
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        tmp.toFile().writeText(text)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(FileEvent(file.toUri().toString(), FileChangeType.Changed))))
    }

    /** Wait until no publish has come for [quietMs]. */
    private fun settle(quietMs: Long = 1500, timeoutMs: Long = 60_000) {
        val end = System.currentTimeMillis() + timeoutMs
        var n = client.diagnostics.size
        var since = System.currentTimeMillis()
        while (System.currentTimeMillis() < end) {
            Thread.sleep(50)
            if (client.diagnostics.size != n) { n = client.diagnostics.size; since = System.currentTimeMillis() }
            else if (System.currentTimeMillis() - since >= quietMs) return
        }
    }

    private fun last(uri: String) = client.diagnostics.lastOrNull { it.uri == uri }

    @Test
    fun `an on-disk burst to an imported module leaves every open importer's diagnostics as the final sources give`() {
        val ws = project()
        val lib = ws.resolve("src/lib.mz")
        val uris = listOf("a", "b", "c").map { open(ws.resolve("src/$it.mz")) }
        settle()
        uris.forEach { assertEquals(emptyList<Diagnostic>(), last(it)?.diagnostics, "a clean start") }

        // Ten writes of lib.mz within 200 ms, ending broken: every importer has an error.
        for (i in 0 until 10) { agentWrite(lib, if (i % 2 == 0) good else bad); Thread.sleep(20) }
        val before = client.diagnostics.size
        settle()
        for (u in uris) assertTrue(last(u)?.diagnostics?.isNotEmpty() == true, "$u shows no error after lib.mz broke: ${last(u)}")
        assertTrue(client.diagnostics.size - before <= 2 * uris.size, "the burst was analyzed per write: ${client.diagnostics.size - before} publishes")

        // And back: the final sources check clean, and so does every importer's last publish.
        for (i in 0 until 10) { agentWrite(lib, if (i % 2 == 0) bad else good); Thread.sleep(20) }
        settle()
        for (u in uris) assertEquals(emptyList<Diagnostic>(), last(u)?.diagnostics, "$u kept a stale error after lib.mz was fixed")
    }

    @Test
    fun `a burst of edits and saves to one document is analyzed once and its last publish is the final text's`() {
        val ws = project()
        val a = ws.resolve("src/a.mz")
        val uri = open(a)
        settle()
        val before = client.diagnostics.count { it.uri == uri }
        val broken = "use lib\n\nlet main = {} -> lib::f { n = \"x\" }\n"
        val fine = "use lib\n\nlet main = {} -> lib::f { n = 2 }\n"
        var version = 1
        for (i in 0 until 10) {
            val text = if (i % 2 == 0) broken else fine
            version++
            a.toFile().writeText(text)
            server.textDocumentService.didChange(DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri, version), listOf(TextDocumentContentChangeEvent(text))))
            server.textDocumentService.didSave(DidSaveTextDocumentParams(TextDocumentIdentifier(uri), text))
            Thread.sleep(20)
        }
        settle()
        val final = last(uri)!!
        assertEquals(emptyList<Diagnostic>(), final.diagnostics, "the last publish is not the final (clean) text's: $final")
        assertEquals(version, final.version, "the last publish names another version than the final one")
        val published = client.diagnostics.count { it.uri == uri } - before
        assertTrue(published <= 2, "ten saves within 200 ms were analyzed $published times")
    }

    private inner class CaptureClient : LanguageClient {
        val diagnostics = ConcurrentLinkedQueue<PublishDiagnosticsParams>()
        override fun telemetryEvent(o: Any?) {}
        override fun publishDiagnostics(p: PublishDiagnosticsParams) { diagnostics.add(p) }
        override fun showMessage(p: MessageParams) {}
        override fun showMessageRequest(p: ShowMessageRequestParams): CompletableFuture<MessageActionItem?> = CompletableFuture.completedFuture(null)
        override fun logMessage(p: MessageParams) {}
    }
}
