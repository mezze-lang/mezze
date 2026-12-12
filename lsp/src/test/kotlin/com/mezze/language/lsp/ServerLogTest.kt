package com.mezze.language.lsp

import com.google.gson.JsonObject
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import org.eclipse.lsp4j.launch.LSPLauncher
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A language server that dies must leave something behind. Before this existed, an uncaught error, an editor that closed the
 * pipe, a SIGTERM and an out-of-memory kill all looked the same: nothing at all.
 */
class ServerLogTest {
    @TempDir lateinit var dir: Path

    private fun open(maxBytes: Long = ServerLog.MAX_BYTES, maxFiles: Int = ServerLog.MAX_FILES): ServerLog =
        ServerLog.open(dir, maxFiles = maxFiles, maxBytes = maxBytes) ?: error("the log should open in a temp dir")

    private fun text(log: ServerLog): String = Files.readString(log.file)

    private fun request(id: String, method: String, uri: String? = null) = RequestMessage().apply {
        this.id = id
        this.method = method
        if (uri != null) params = JsonObject().apply { add("textDocument", JsonObject().apply { addProperty("uri", uri) }) }
    }

    private fun notification(method: String) = NotificationMessage().apply { this.method = method }

    @Test fun `a crash is written with its thread, stack, memory and what was in flight`() {
        val log = open()
        log.observe(request("7", "textDocument/hover", "file:///proj/src/todos.mz"))
        log.crash("test", Thread.currentThread(), IllegalStateException("boom"))
        val t = text(log)
        assertTrue("=== CRASH: test ===" in t, t)
        assertTrue("IllegalStateException: boom" in t, t)
        assertTrue("thread: ${Thread.currentThread().name}" in t, t)
        assertTrue("heap:" in t, t)
        assertTrue("in flight (1)" in t && "textDocument/hover todos.mz" in t, t)
    }

    @Test fun `an exception that kills any thread reaches the log`() {
        val log = open()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            log.installUncaughtHandler()
            val worker = Thread({ throw RuntimeException("worker died") }, "a-worker")
            worker.start(); worker.join(5000)
        } finally { Thread.setDefaultUncaughtExceptionHandler(previous) }
        val t = text(log)
        assertTrue("thread: a-worker" in t && "worker died" in t, t)
    }

    @Test fun `what the server prints to stderr is copied, and still printed`() {
        val original = System.err
        val shown = java.io.ByteArrayOutputStream()
        val real = PrintStream(shown, true)
        System.setErr(real)
        try {
            val fresh = ServerLog.open(dir.resolve("copy"))!!
            fresh.installStderrCopy()
            System.err.println("[mezze] something happened")
            System.err.flush()
            assertTrue("something happened" in text(fresh), text(fresh))
            assertTrue("something happened" in shown.toString(), "the original stderr must still receive it")
        } finally { System.setErr(original) }
    }

    @Test fun `a failed response is warned with the request it answered`() {
        val log = open()
        log.observe(request("3", "textDocument/hover"))
        log.observe(ResponseMessage().apply { id = "3"; error = ResponseError(-32603, "nope", null) })
        assertTrue("request 3 (textDocument/hover) failed: nope" in text(log), text(log))
    }

    @Test fun `a run that was sent exit ends clean`() {
        val log = open()
        log.observe(request("1", "shutdown"))
        log.observe(notification("exit"))
        log.shutdown("test")
        assertTrue("clean: the editor sent exit" in text(log), text(log))
    }

    @Test fun `a clean ending is one short line`() {
        val log = open()
        log.observe(request("1", "textDocument/hover"))
        log.observe(request("2", "shutdown"))
        log.observe(notification("exit"))
        log.shutdown("process exit")
        val t = text(log)
        assertTrue("clean: the editor sent exit" in t, t)
        assertFalse("heap:" in t || "last " in t || "in flight" in t, "a clean ending should not dump memory and messages: $t")
    }

    @Test fun `an idle server writes no heartbeat`() {
        val log = open()
        log.observe(request("1", "workspace/symbol"))
        log.observe(ResponseMessage().apply { id = "1" })
        log.heartbeat()
        val after = text(log).lines().count { "heartbeat" in it }
        log.heartbeat(); log.heartbeat()
        assertEquals(1, after, text(log))
        assertEquals(after, text(log).lines().count { "heartbeat" in it }, "nothing happened, so nothing is written: ${text(log)}")
    }

    @Test fun `a request that never gets a response keeps the heartbeat going`() {
        val log = open()
        log.observe(request("1", "textDocument/hover"))
        log.heartbeat(); log.heartbeat()
        assertEquals(2, text(log).lines().count { "heartbeat" in it }, text(log))
    }

    @Test fun `the boot line on stderr is not repeated in the log`() {
        val original = System.err
        try {
            System.setErr(PrintStream(java.io.ByteArrayOutputStream(), true))
            val fresh = ServerLog.open(dir.resolve("boot"))!!
            fresh.installStderrCopy()
            System.err.println("[mezze-lsp] booting 1.0, log: x")
            System.err.println("a real problem")
            System.err.flush()
            assertFalse("booting" in text(fresh), text(fresh))
            assertTrue("a real problem" in text(fresh), text(fresh))
        } finally { System.setErr(original) }
    }

    @Test fun `a run told to shut down that never gets exit says so`() {
        val log = open()
        log.observe(request("1", "shutdown"))
        log.shutdown("test")
        assertTrue("sent shutdown but never exit" in text(log), text(log))
    }

    @Test fun `a run that was told nothing says no request was received`() {
        val log = open()
        log.observe(request("9", "textDocument/completion"))
        log.shutdown("SIGTERM")
        val t = text(log)
        assertTrue("ended (SIGTERM)" in t && "NO shutdown or exit request was received" in t, t)
        assertTrue("textDocument/completion" in t, "the request in flight when it ended should be shown: $t")
    }

    @Test fun `the ending is written once however many things report it`() {
        val log = open()
        log.shutdown("a"); log.shutdown("b"); log.shutdown("c")
        assertEquals(1, Regex("ended \\(").findAll(text(log)).count(), text(log))
    }

    @Test fun `the heartbeat shows memory and the request in flight`() {
        val log = open()
        log.observe(request("5", "workspace/symbol"))
        log.heartbeat()
        val t = text(log)
        assertTrue("heartbeat heap:" in t && "in flight: 1" in t && "workspace/symbol" in t, t)
    }

    @Test fun `a full log still records the crash and the ending`() {
        val log = open(maxBytes = 300)
        repeat(50) { log.info("filler line number $it to use up the space") }
        log.crash("late", Thread.currentThread(), RuntimeException("after the cap"))
        log.shutdown("test")
        val t = text(log)
        assertTrue("log full" in t, t)
        assertTrue("after the cap" in t && "ended (test)" in t, "the death must be written even when the log is full: $t")
        assertFalse("filler line number 49" in t, "lines after the cap should be dropped")
    }

    @Test fun `only the newest logs are kept`() {
        repeat(12) { Files.writeString(dir.resolve("lsp-2026010${it % 10}-0000${it / 10}0-pid$it.log"), "x") }
        Files.writeString(dir.resolve("notes.txt"), "not a log")
        ServerLog.prune(dir, keep = 9)
        val left = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }
        assertEquals(9, left.count { it.startsWith("lsp-") }, left.toString())
        assertTrue("notes.txt" in left, "files that are not logs are left alone")
    }

    @Test fun `a long stack, such as a stack overflow, is cut to its ends`() {
        fun deep(n: Int): Nothing = if (n == 0) throw StackOverflowError("deep") else deep(n - 1)
        val e = try { deep(400); null } catch (e: StackOverflowError) { e }!!
        val trace = ServerLog.trimmed(e)
        assertTrue(trace.lines().size < 100, "${trace.lines().size} lines")
        assertTrue("more lines" in trace, trace)
    }

    @Test fun `an unusable directory gives no log and does not throw`() {
        val file = Files.writeString(dir.resolve("a-file"), "not a directory")
        assertNull(ServerLog.open(file.resolve("below")))
    }

    @Test fun `the log directory follows MEZZE_LSP_LOG_DIR, then MEZZE_HOME, then the home directory`() {
        assertEquals(Path.of("/x"), ServerLog.defaultDir({ if (it == "MEZZE_LSP_LOG_DIR") "/x" else "/y" }, "/home/u"))
        assertEquals(Path.of("/y/logs/lsp"), ServerLog.defaultDir({ if (it == "MEZZE_HOME") "/y" else null }, "/home/u"))
        assertEquals(Path.of("/home/u/.mezze/logs/lsp"), ServerLog.defaultDir({ null }, "/home/u"))
    }

    @Test fun `the newest log is found by name`() {
        Files.writeString(dir.resolve("lsp-20260101-000000-pid1.log"), "a")
        Files.writeString(dir.resolve("lsp-20261212-120000-pid2.log"), "b")
        assertEquals("lsp-20261212-120000-pid2.log", ServerLog.latest(dir)?.fileName.toString())
    }

    /** The case that mattered: an editor that just closes the pipe, with no shutdown and no exit. */
    @Test fun `an editor that closes the pipe is recorded as ending without a request`() {
        val log = open()
        val opener = com.mezze.language.store.MezzeStoreOpener { _ -> com.mezze.language.store.InMemoryMezzeStore() }
        com.mezze.language.store.MezzeStoreOpener.register(opener)
        val clientToServer = PipedOutputStream()
        val serverIn = PipedInputStream(clientToServer)
        val serverToClient = PipedOutputStream()
        val clientIn = PipedInputStream(serverToClient)
        val serverThread = Thread({ startServer(serverIn, serverToClient, "test", log) }, "log-test-server").apply { isDaemon = true; start() }

        val client = object : LanguageClient {
            override fun telemetryEvent(o: Any?) {}
            override fun publishDiagnostics(d: PublishDiagnosticsParams) {}
            override fun showMessage(m: MessageParams) {}
            override fun showMessageRequest(r: ShowMessageRequestParams): CompletableFuture<MessageActionItem?> = CompletableFuture.completedFuture(null)
            override fun logMessage(m: MessageParams) {}
        }
        val workspace = Files.createDirectories(dir.resolve("ws"))
        Files.writeString(workspace.resolve("Mezze.toml"), "[package]\nname = \"w\"\nversion = \"0.0.1\"\n\n[[app]]\nname = \"w\"\npath = \"src/app.mz\"\nentry = \"main\"\n\n[dependencies]\n")
        val launcher = LSPLauncher.createClientLauncher(client, clientIn, clientToServer)
        launcher.startListening()
        launcher.remoteProxy.initialize(InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(workspace.toUri().toString(), "w"))
        }).get(20, TimeUnit.SECONDS)

        clientToServer.close() // the editor goes away: no shutdown, no exit
        serverThread.join(10_000)
        assertFalse(serverThread.isAlive, "the server should end when its input closes")

        val t = text(log)
        assertTrue("request" in t && "initialize" in t, "the initialize request should be recorded: $t")
        assertTrue("ended (message loop ended)" in t && "NO shutdown or exit request was received" in t, t)
        assertFalse("Root file exists" in t && "Looking for Mezze.toml" in t, "the server's startup chatter belongs on the editor channel, not in the crash log: $t")
        assertSame(opener, com.mezze.language.store.MezzeStoreOpener.current(), "the server must not replace a store opener that is already registered")
    }
}
