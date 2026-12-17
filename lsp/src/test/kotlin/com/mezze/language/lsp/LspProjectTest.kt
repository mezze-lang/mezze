package com.mezze.language.lsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.messages.Either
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
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The editor on a project of several modules — records, variants, an effect, an ability and its impl, a module
 * imported whole, one imported under an alias, one in a folder, and the standard library — driven through real
 * JSON-RPC: every answer crosses the wire as an editor sees it (so an item's `data` comes back as JSON, not as the
 * string the server put there).
 */
class LspProjectTest {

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
        executor = Executors.newSingleThreadExecutor { r -> Thread(r, "lsp-project-server").apply { isDaemon = true } }
        executor.submit { try { startServer(sIn, sOut, "project-test") } catch (_: Throwable) {} }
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

    // ===== The project ===================================================

    private val model = """
        ## A user of the shop.
        pub type User = { id: Int, name: Str, email: Str }

        pub type Status = | Active, Suspended { reason: Str }, Deleted |

        pub let mk_user = { id: Int, name: Str } -> { id = id, name = name, email = "x" }

        pub let status_label = { s: Status } -> match s is
          Active -> "active"
          Suspended { reason } -> reason
          Deleted -> "deleted"
    """.trimIndent()

    private val shapes = """
        ability Describe for 'a where {
          describe : { it: 'a } -> Str
        }

        pub type Shape = | Circle { r: Int }, Rect { w: Int, h: Int } |

        impl Describe for Shape where {
          describe = { it } -> "shape"
        }

        pub let area = { s: Shape } -> match s is
          Circle { r } -> 3 * r * r
          Rect { w, h } -> w * h

        pub let label : { x: 'a } with Describe 'a -> Str = { x } -> x.describe {}
    """.trimIndent()

    private val store = """
        use model::{ User, mk_user }

        effect Repo where {
          find : { id: Int } -> Option User,
          save : { u: User } -> {}
        }

        pub type MemRepo = | MemRepo |

        impl Repo for MemRepo where {
          find = { id } -> Some { val = mk_user { id = id, name = "x" } },
          save = { u } -> {}
        }
    """.trimIndent()

    private val text = """
        pub let shout = { s: Str } -> s

        pub let greet = { name: Str, polite: Bool } -> if polite then name else "hey"
    """.trimIndent()

    private val app = """
        use model::{ User, mk_user, status_label }
        use shapes::{ Shape, area, label }
        use store::{ Repo, MemRepo }
        use util::text as t
        use std::effects::log::{ println, Console }
        use std::collections::list

        let total_area = { shapes: List Shape } -> list::fold_left { xs = shapes, init = 0, f = { acc, x } -> acc + area { s = x } }

        let describe_user = { u: User } -> do
          let greeting = t::greet { name = u.name, polite = True }
          "${'$'}(greeting) <${'$'}(u.email)>"

        let lookup = { id: Int } -> Repo.find { id = id }

        let main = {} -> perform Console in perform MemRepo in do
          let u = mk_user { id = 1, name = "ada" }
          let s = Suspended { reason = "spam" }
          println { msg = describe_user { u } }
          println { msg = status_label { s = s } }
          println { msg = label { x = Circle { r = 2 } } }
          match lookup { id = 2 } is
            Some { val } -> println { msg = t::shout { s = val.name } }
            None -> println { msg = "none" }
    """.trimIndent()

    private lateinit var ws: Path

    private fun uri(name: String): String = ws.resolve("src/$name").toUri().toString()

    /** Write the project under [dir], open it, open every module, and wait for each module's diagnostics. */
    private fun openShop(dir: String = "shop") {
        ws = tempDir.resolve(dir).also { it.toFile().mkdirs() }
        ws.resolve("Mezze.toml").toFile().writeText("""
            [package]
            name = "shop"
            version = "0.0.1"

            [[app]]
            name = "shop"
            path = "src/app.mz"
            entry = "main"

            [dependencies]

            [dev-dependencies]
        """.trimIndent())
        val files = listOf("model.mz" to model, "shapes.mz" to shapes, "store.mz" to store, "util/text.mz" to text, "app.mz" to app)
        for ((name, content) in files) ws.resolve("src/$name").toFile().apply { parentFile.mkdirs() }.writeText(content + "\n")
        server.initialize(InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(ws.toUri().toString(), "shop"))
        }).get(30, TimeUnit.SECONDS)
        server.initialized(InitializedParams())
        for ((name, content) in files) {
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri(name), "mezze", 1, content + "\n")))
        }
        for ((name, _) in files) assertNotNull(client.awaitDiagnostics(uri(name), 20_000), "diagnostics for $name")
    }

    private fun source(name: String): String = when (name) {
        "model.mz" -> model; "shapes.mz" -> shapes; "store.mz" -> store; "util/text.mz" -> text; "app.mz" -> app
        else -> error(name)
    }

    /** The position of the [nth] occurrence of [needle] in [file], moved [offset] characters into it. */
    private fun at(file: String, needle: String, offset: Int = 0, nth: Int = 1): Position {
        val src = source(file)
        var idx = -1
        repeat(nth) { idx = src.indexOf(needle, idx + 1); assertTrue(idx >= 0, "`$needle` in $file") }
        val o = idx + offset
        val before = src.substring(0, o)
        return Position(before.count { it == '\n' }, o - (before.lastIndexOf('\n') + 1))
    }

    private fun lineOf(file: String, line: Int): String = source(file).lines()[line]

    private fun textAt(file: String, r: Range): String {
        assertEquals(r.start.line, r.end.line, "a one-line range: $r")
        return lineOf(file, r.start.line).substring(r.start.character, r.end.character)
    }

    private fun fileOf(uri: String): String = ws.relativize(Path.of(java.net.URI(uri)).toRealPath().let { ws.toRealPath().relativize(it) }.let { ws.resolve(it) })
        .toString().removePrefix("src/")

    private fun definition(file: String, pos: Position): List<Location> =
        server.textDocumentService.definition(DefinitionParams(TextDocumentIdentifier(uri(file)), pos)).get(10, TimeUnit.SECONDS)
            .let { if (it.isLeft) it.left else it.right.map { l -> Location(l.targetUri, l.targetSelectionRange) } }

    private fun rename(file: String, pos: Position, newName: String): WorkspaceEdit =
        server.textDocumentService.rename(RenameParams(TextDocumentIdentifier(uri(file)), pos, newName)).get(10, TimeUnit.SECONDS)

    /** The message a refused request answers with. */
    private fun refusal(call: () -> Any?): String {
        val e = assertThrows(ExecutionException::class.java) { call() }
        return e.cause?.message ?: e.message ?: ""
    }

    /** The edited text of every file a [WorkspaceEdit] touches, each edit applied to the source it was made for. */
    private fun applied(edit: WorkspaceEdit): Map<String, String> = edit.changes.map { (u, edits) ->
        val file = fileOf(u)
        val lines = source(file).split("\n")
        fun offset(p: Position) = lines.take(p.line).sumOf { it.length + 1 } + p.character
        var out = source(file)
        val sorted = edits.sortedByDescending { offset(it.range.start) }
        // No two edits of one file may overlap: an editor refuses the whole rename if they do.
        sorted.zipWithNext().forEach { (later, earlier) ->
            assertTrue(offset(earlier.range.end) <= offset(later.range.start), "overlapping edits in $file: $edits")
        }
        for (e in sorted) out = out.substring(0, offset(e.range.start)) + e.newText + out.substring(offset(e.range.end))
        file to out
    }.toMap()

    // ===== Workspace ======================================================

    @Test
    fun `a workspace folder whose path needs escaping in a URI is the project`() {
        // `My Shop` is `My%20Shop` in the folder's URI: read as a path with its escapes, it named no directory,
        // so no module of the project resolved and every import failed.
        openShop("My Shop é")
        val appDiags = client.awaitDiagnostics(uri("app.mz"), 10_000)!!.diagnostics
        assertEquals(emptyList<String>(), appDiags.filter { it.severity == DiagnosticSeverity.Error }.map { it.message.lines().first() })
    }

    // ===== Rename =========================================================

    @Test
    fun `renaming a top-level function renames its declaration, every use and every import of it, and nothing else`() {
        openShop()
        val fromDecl = applied(rename("model.mz", at("model.mz", "let mk_user", 4), "make_user"))
        val fromUse = applied(rename("app.mz", at("app.mz", "mk_user { id = 1", 2), "make_user"))
        for (edited in listOf(fromDecl, fromUse)) {
            assertEquals(setOf("model.mz", "app.mz", "store.mz"), edited.keys)
            assertEquals(model.replace("mk_user", "make_user"), edited["model.mz"])
            assertEquals(app.replace("mk_user", "make_user"), edited["app.mz"])
            assertEquals(store.replace("mk_user", "make_user"), edited["store.mz"])
        }
    }

    @Test
    fun `renaming a function used through a module alias keeps the qualifier`() {
        openShop()
        val edited = applied(rename("app.mz", at("app.mz", "t::greet", 4), "welcome"))
        assertEquals(app.replace("t::greet", "t::welcome"), edited["app.mz"])
        assertEquals(text.replace("let greet", "let welcome"), edited["util/text.mz"])
    }

    @Test
    fun `renaming a local renames that binding only — not another function's binding of the same name`() {
        openShop()
        // `u` of main, from where it is bound: `describe_user`'s parameter `u` is another binding.
        val edited = applied(rename("app.mz", at("app.mz", "let u =", 4), "person"))
        val expected = app.replace("let u = mk_user", "let person = mk_user")
            .replace("describe_user { u }", "describe_user { u = person }")
        assertEquals(expected, edited["app.mz"])
        // A do-block local, from where it is bound and from a use inside an interpolation.
        for (pos in listOf(at("app.mz", "let greeting", 4), at("app.mz", "(greeting)", 1))) {
            assertEquals(app.replace("greeting", "salutation"), applied(rename("app.mz", pos, "salutation"))["app.mz"])
        }
    }

    @Test
    fun `renaming a pattern binding written once for field and variable keeps the field`() {
        openShop()
        val edited = applied(rename("app.mz", at("app.mz", "Some { val }", 7), "found"))
        assertEquals(app.replace("Some { val }", "Some { val = found }").replace("val.name", "found.name"), edited["app.mz"])
    }

    @Test
    fun `a rename that would change the program is refused, saying why`() {
        openShop()
        val td = server.textDocumentService
        // A parameter's name is the field its callers pass.
        val param = at("app.mz", "{ u: User }", 2)
        assertTrue(refusal { td.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri("app.mz")), param)).get(10, TimeUnit.SECONDS) }.contains("parameter"))
        assertTrue(refusal { rename("app.mz", param, "who") }.contains("parameter"))
        // A name the standard library declares.
        assertTrue(refusal { rename("app.mz", at("app.mz", "println { msg = describe", 2), "say") }.contains("outside this project"))
        // A name that is no name, or of the other kind.
        assertTrue(refusal { rename("app.mz", at("app.mz", "let u =", 4), "Main") }.contains("capital"))
        assertTrue(refusal { rename("app.mz", at("app.mz", "let u =", 4), "two words") }.contains("not a name"))
        // A name already used where the binding is: the renamed binding would capture it.
        assertTrue(refusal { rename("app.mz", at("app.mz", "let u =", 4), "mk_user") }.contains("capture"))
        // A record field is not renamed by renaming a variable — and not silently "renamed" to nothing either.
        assertTrue(refusal { rename("app.mz", at("app.mz", "u.email", 3), "mail") }.isNotEmpty())
    }

    // ===== References and highlights =====================================

    @Test
    fun `references of a top-level function name each use, each import, and the declaration — the names only`() {
        openShop()
        val refs = server.textDocumentService.references(ReferenceParams(TextDocumentIdentifier(uri("model.mz")), at("model.mz", "let mk_user", 4), ReferenceContext(true)))
            .get(10, TimeUnit.SECONDS)
        assertEquals(5, refs.size, "$refs")
        refs.forEach { assertEquals("mk_user", textAt(fileOf(it.uri), it.range)) }
        assertEquals(mapOf("model.mz" to 1, "app.mz" to 2, "store.mz" to 2), refs.groupingBy { fileOf(it.uri) }.eachCount())
    }

    @Test
    fun `references and highlights of a local start from where it is bound and stay with that binding`() {
        openShop()
        val td = server.textDocumentService
        val refs = td.references(ReferenceParams(TextDocumentIdentifier(uri("app.mz")), at("app.mz", "let greeting", 4), ReferenceContext(true))).get(10, TimeUnit.SECONDS)
        assertEquals(listOf(at("app.mz", "greeting").line, at("app.mz", "(greeting)").line), refs.map { it.range.start.line })
        val hl = td.documentHighlight(DocumentHighlightParams(TextDocumentIdentifier(uri("app.mz")), at("app.mz", "let u =", 4))).get(10, TimeUnit.SECONDS)
        assertEquals(listOf(at("app.mz", "let u =", 4).line to DocumentHighlightKind.Write, at("app.mz", "describe_user { u }").line to DocumentHighlightKind.Read),
            hl.map { it.range.start.line to it.kind })
    }

    @Test
    fun `the references lens counts uses, not the declaration`() {
        openShop()
        val lenses = server.textDocumentService.codeLens(CodeLensParams(TextDocumentIdentifier(uri("app.mz")))).get(10, TimeUnit.SECONDS)
        val titles = lenses.filter { it.command?.command == "mezze.showReferences" }.associate { it.range.start.line to it.command.title }
        // `total_area` and `main` are used nowhere: no lens. `describe_user` and `lookup` once each.
        assertEquals(mapOf(at("app.mz", "let describe_user").line to "1 reference", at("app.mz", "let lookup").line to "1 reference"), titles)
    }

    @Test
    fun `inlining a local replaces its uses only, parenthesised`() {
        openShop()
        val acts = server.textDocumentService.codeAction(CodeActionParams(TextDocumentIdentifier(uri("app.mz")),
            Range(at("app.mz", "let u =", 4), at("app.mz", "let u =", 4)), CodeActionContext(emptyList()))).get(10, TimeUnit.SECONDS)
        val inline = acts.mapNotNull { if (it.isRight) it.right else null }.single { it.title == "Inline binding `u`" }
        val edited = applied(inline.edit)["app.mz"]!!
        assertFalse(edited.contains("let u ="), edited)
        assertTrue(edited.contains("describe_user { u = (mk_user { id = 1, name = \"ada\" }) }"), edited)
        // describe_user's own `u` is untouched.
        assertTrue(edited.contains("t::greet { name = u.name") && edited.contains("${'$'}(u.email)"), edited)
    }

    // ===== Definitions ====================================================

    @Test
    fun `go to definition reaches fields, constructors, types, modules and operations`() {
        openShop()
        fun def(file: String, needle: String, offset: Int, nth: Int = 1): Pair<String, String> {
            val l = definition(file, at(file, needle, offset, nth)).single()
            val target = fileOf(l.uri)
            return target to (if (l.range.start == l.range.end) "<start>" else Path.of(java.net.URI(l.uri)).toFile().readLines()[l.range.start.line].substring(l.range.start.character, l.range.end.character))
        }
        assertEquals("model.mz" to "name", def("app.mz", "u.name", 2))               // a record field
        assertEquals("model.mz" to "reason", def("app.mz", "reason =", 1))            // a constructor's field
        assertEquals("model.mz" to "Suspended", def("app.mz", "Suspended {", 2))      // a constructor
        assertEquals("model.mz" to "User", def("app.mz", "{ u: User }", 6))           // a type, not the `use` naming it
        assertEquals("model.mz" to "User", def("app.mz", "use model::{ User", 13))    // a name in a `use`
        assertEquals("model.mz" to "<start>", def("app.mz", "use model", 5))          // a module path
        assertEquals("util/text.mz" to "<start>", def("app.mz", "t::greet", 0))      // a module alias
        assertEquals("util/text.mz" to "<start>", def("app.mz", "as t", 3))
        assertEquals("shapes.mz" to "describe", def("shapes.mz", "x.describe", 3))    // an ability operation
        assertEquals("greeting", definition("app.mz", at("app.mz", "(greeting)", 1)).single().let { textAt("app.mz", it.range) })
        // A function of a module imported whole, in the standard library.
        val fold = definition("app.mz", at("app.mz", "list::fold_left", 8)).single()
        assertTrue(fold.uri.endsWith("std/collections/list.mz"), fold.uri)
        assertEquals("fold_left", Path.of(java.net.URI(fold.uri)).toFile().readLines()[fold.range.start.line].substring(fold.range.start.character, fold.range.end.character))
    }

    @Test
    fun `type definition of a local reaches its record type, and implementation of an effect its impls`() {
        openShop()
        val td = server.textDocumentService
        val ty = td.typeDefinition(TypeDefinitionParams(TextDocumentIdentifier(uri("app.mz")), at("app.mz", "let u =", 4))).get(10, TimeUnit.SECONDS).left.single()
        assertEquals("model.mz", fileOf(ty.uri))
        assertEquals(at("model.mz", "pub type User").line, ty.range.start.line)
        val impls = td.implementation(ImplementationParams(TextDocumentIdentifier(uri("app.mz")), at("app.mz", "Repo.find", 1))).get(10, TimeUnit.SECONDS).left
        assertEquals(listOf("store.mz" to at("store.mz", "impl Repo").line), impls.map { fileOf(it.uri) to it.range.start.line })
    }

    // ===== Hover ==========================================================

    @Test
    fun `hover on a type of another module of the project shows its declaration, and an alias its module`() {
        openShop()
        fun hover(file: String, pos: Position): String = server.textDocumentService.hover(HoverParams(TextDocumentIdentifier(uri(file)), pos))
            .get(10, TimeUnit.SECONDS)!!.contents.right.value
        val user = hover("app.mz", at("app.mz", "{ u: User }", 6))
        assertTrue(user.contains("User : { id: Int, name: Str, email: Str }"), user)
        val alias = hover("app.mz", at("app.mz", "t::greet", 0))
        assertTrue(alias.contains("module util::text") && alias.contains("`greet`"), alias)
        // The effect a performer handles links to the module declaring it, not to this one.
        val perf = hover("app.mz", at("app.mz", "MemRepo in", 2))
        assertTrue(Regex("""handles effect \[`Repo`]\(file:///[^)]*/src/store\.mz#L3,1\)""").containsMatchIn(perf), perf)
    }

    // ===== Signature help =================================================

    @Test
    fun `signature help names the innermost call — qualified, an effect operation, a constructor`() {
        openShop()
        fun sig(needle: String, offset: Int): Pair<String, Int>? =
            server.textDocumentService.signatureHelp(SignatureHelpParams(TextDocumentIdentifier(uri("app.mz")), at("app.mz", needle, offset)))
                .get(10, TimeUnit.SECONDS)?.let { it.signatures.single().label to it.activeParameter }
        assertEquals("t::greet { name: Str, polite: Bool } -> Str" to 1, sig("polite = True", 9))
        assertEquals("Repo.find { id: Int } -> Option User" to 0, sig("Repo.find { id", 11))
        assertEquals("Suspended { reason: Str } -> Status" to 0, sig("Suspended { reason", 12))
        // Inside `Circle { … }` inside `label { … }` inside `println { … }`: the constructor.
        assertEquals("Circle { r: Int } -> Shape" to 0, sig("Circle { r", 9))
        assertTrue(sig("list::fold_left { xs", 17)!!.first.startsWith("list::fold_left { xs: List Shape, init: Int"))
    }

    // ===== Outline, folding, tokens =======================================

    @Test
    fun `the outline spans each declaration and selects its name, in source order`() {
        openShop()
        val syms = server.textDocumentService.documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(uri("model.mz")))).get(10, TimeUnit.SECONDS)
            .map { it.right }
        assertEquals(listOf("User", "Status", "mk_user", "status_label"), syms.map { it.name })
        for (s in syms) assertEquals(s.name, textAt("model.mz", s.selectionRange))
        val label = syms.single { it.name == "status_label" }
        assertEquals(at("model.mz", "pub let status_label").line to at("model.mz", "Deleted -> ").line, label.range.start.line to label.range.end.line)
        assertEquals(listOf("id", "name", "email"), syms.single { it.name == "User" }.children.map { textAt("model.mz", it.selectionRange) })
    }

    @Test
    fun `a do block, a match and the imports fold`() {
        openShop()
        val folds = server.textDocumentService.foldingRange(FoldingRangeRequestParams(TextDocumentIdentifier(uri("app.mz")))).get(10, TimeUnit.SECONDS)
            .map { Triple(it.startLine, it.endLine, it.kind) }.toSet()
        val last = app.lines().size - 1
        assertTrue(Triple(0, 5, FoldingRangeKind.Imports) in folds, "$folds")
        assertTrue(folds.any { it.first == at("app.mz", "let describe_user").line && it.second == at("app.mz", "\"${'$'}(greeting)").line }, "$folds")
        assertTrue(folds.any { it.first == at("app.mz", "let main").line && it.second == last }, "$folds")
        assertTrue(folds.any { it.first == at("app.mz", "match lookup").line && it.second == last }, "$folds")
    }

    @Test
    fun `semantic tokens put a typed parameter and a constructor on their names`() {
        openShop()
        val legend = listOf("namespace", "type", "function", "variable", "parameter", "property", "enumMember")
        val data = server.textDocumentService.semanticTokensFull(SemanticTokensParams(TextDocumentIdentifier(uri("app.mz")))).get(10, TimeUnit.SECONDS).data
        val toks = mutableListOf<Pair<String, Int>>()  // (text, type index)
        var line = 0; var col = 0
        for (i in data.indices step 5) {
            if (data[i] > 0) { line += data[i]; col = data[i + 1] } else col += data[i + 1]
            toks += lineOf("app.mz", line).substring(col, col + data[i + 2]) to data[i + 3]
        }
        // Each token's text is a name: a typed parameter's name was placed after its type (`} -> l`), and a
        // constructor's covered its payload (`Suspended { reason = "spam" }`).
        for ((t, _) in toks) assertTrue(Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(t), "token text `$t` in $toks")
        assertTrue(toks.any { it.first == "Suspended" }, "$toks")
        assertTrue(toks.any { it.first == "shapes" }, "$toks")
        assertTrue(legend.isNotEmpty())
    }

    // ===== Call hierarchy =================================================

    @Test
    fun `call hierarchy lists who calls a function and what it calls`() {
        openShop()
        val td = server.textDocumentService
        val item = td.prepareCallHierarchy(CallHierarchyPrepareParams(TextDocumentIdentifier(uri("app.mz")), at("app.mz", "let describe_user", 4)))
            .get(10, TimeUnit.SECONDS).single()
        val incoming = td.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(item)).get(10, TimeUnit.SECONDS)
        assertEquals(listOf("main"), incoming.map { it.from.name })
        assertEquals(listOf("describe_user"), incoming.single().fromRanges.map { textAt("app.mz", it) })
        val outgoing = td.callHierarchyOutgoingCalls(CallHierarchyOutgoingCallsParams(item)).get(10, TimeUnit.SECONDS)
        assertEquals(listOf("greet"), outgoing.map { it.to.name })
    }

    // ===== Completion =====================================================

    private fun completions(file: String, pos: Position): List<CompletionItem> =
        server.textDocumentService.completion(CompletionParams(TextDocumentIdentifier(uri(file)), pos)).get(10, TimeUnit.SECONDS)
            .let { if (it.isLeft) it.left else it.right.items }

    @Test
    fun `completion after a dot in an interpolation after a less-than sign offers the record's fields`() {
        openShop()
        // `"… <$(u.` — the `<` is text of the string, not an effect row.
        val labels = completions("app.mz", at("app.mz", "<${'$'}(u.", 5)).map { it.label }.toSet()
        assertEquals(setOf("id", "name", "email"), labels)
    }

    @Test
    fun `completion where a type is written offers the built-in types too`() {
        openShop()
        val labels = completions("app.mz", at("app.mz", "{ u: User }", 5)).map { it.label }
        assertTrue(labels.containsAll(listOf("Int", "Str", "List", "Option", "User", "Shape")), "$labels")
    }

    @Test
    fun `completion ranks the names in scope before the members of a module imported whole`() {
        openShop()
        val items = completions("app.mz", at("app.mz", "t::greet", 0)).sortedBy { it.sortText }
        val firstQualified = items.indexOfFirst { "::" in it.label }
        val mkUser = items.indexOfFirst { it.label == "mk_user" }
        assertTrue(mkUser in 0 until firstQualified, "mk_user at $mkUser, first `m::x` at $firstQualified: ${items.take(12).map { it.label }}")
    }

    /** Captures publishDiagnostics. */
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
