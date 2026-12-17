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

        pub let name_of = { r } -> r.name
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
    private lateinit var initResult: InitializeResult

    private fun uri(name: String): String = ws.resolve("src/$name").toUri().toString()

    /** Write the project under [dir], open it, open every module, and wait for each module's diagnostics. */
    private fun openShop(dir: String = "shop", extra: Map<String, String> = emptyMap()) {
        extras = extra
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
        val files = listOf("model.mz" to model, "shapes.mz" to shapes, "store.mz" to store, "util/text.mz" to text, "app.mz" to app) + extra.toList()
        for ((name, content) in files) ws.resolve("src/$name").toFile().apply { parentFile.mkdirs() }.writeText(content + "\n")
        initResult = server.initialize(InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(ws.toUri().toString(), "shop"))
        }).get(30, TimeUnit.SECONDS)
        server.initialized(InitializedParams())
        for ((name, content) in files) {
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri(name), "mezze", 1, content + "\n")))
        }
        for ((name, _) in files) assertNotNull(client.awaitDiagnostics(uri(name), 20_000), "diagnostics for $name")
    }

    private var extras: Map<String, String> = emptyMap()

    private fun source(name: String): String = when (name) {
        "model.mz" -> model; "shapes.mz" -> shapes; "store.mz" -> store; "util/text.mz" -> text; "app.mz" -> app
        else -> extras[name] ?: error(name)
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
        // A parameter of a function no `let` names: whoever calls it (here the standard library's fold) passes the field.
        val param = at("app.mz", "{ acc, x }", 2)
        assertTrue(refusal { td.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri("app.mz")), param)).get(10, TimeUnit.SECONDS) }.contains("no `let` names"))
        assertTrue(refusal { rename("app.mz", param, "total") }.contains("no `let` names"))
        // A name the standard library declares.
        assertTrue(refusal { rename("app.mz", at("app.mz", "println { msg = describe", 2), "say") }.contains("outside this project"))
        // A name that is no name, or of the other kind.
        assertTrue(refusal { rename("app.mz", at("app.mz", "let u =", 4), "Main") }.contains("capital"))
        assertTrue(refusal { rename("app.mz", at("app.mz", "let u =", 4), "two words") }.contains("not a name"))
        // A name already used where the binding is: the renamed binding would capture it.
        assertTrue(refusal { rename("app.mz", at("app.mz", "let u =", 4), "mk_user") }.contains("capture"))
        // A field read off a variable is the field of the variable's type — renamed as one, never the variable.
        val field = applied(rename("app.mz", at("app.mz", "u.email", 3), "mail"))
        assertEquals(app.replace("u.email", "u.mail"), field["app.mz"])
    }

    // ===== Parameters: the field every call passes =========================

    private val people = """
        use std::collections::list

        pub let welcome = { name, polite: Bool } -> do
          let line = if polite then name else "hey"
          { name, line }

        pub let again = { name } -> welcome { name, polite = False }

        pub let count = { name: Str, n: Int } -> if n == 0 then name else count { name, n = n - 1 }

        pub let typed : { name: Str } -> Str = { name } -> name

        let echo = { x: Str } -> x

        pub let all = { names: List Str } -> list::map { xs = names, f = echo }

        pub let spread_me = { name: Str, n: Int } -> name

        pub let part = { name: Str, n: Int } -> name

        pub let local_fn = {} -> do
          let inner = { name: Str } -> name
          inner { name = "x" }
    """.trimIndent()

    private val caller = """
        use people::{ welcome, typed, spread_me, part }
        use people as p

        let a = { name: Str } -> welcome { name, polite = True }

        let b = {} -> p::welcome { name = "Sam", polite = False }

        let c = {} -> "Sam" |> welcome { name = @, polite = True }

        let d = {} -> typed { name = "x" }

        let e = {} -> do
          let r = { name = "x", n = 1 }
          spread_me { ...r }

        let f = {} -> do
          let pp = part { n = 1 }
          pp { name = "x" }
    """.trimIndent()

    private fun openPeople() = openShop(extra = mapOf("people.mz" to people, "caller.mz" to caller))

    @Test
    fun `renaming a parameter renames it in the body and as the field every call passes, in every module`() {
        openPeople()
        // From the binder and from a use in the body: the same rename.
        for (pos in listOf(at("people.mz", "welcome = { name", 12), at("people.mz", "then name", 5))) {
            val edited = applied(rename("people.mz", pos, "who"))
            assertEquals(setOf("people.mz", "caller.mz"), edited.keys)
            assertEquals(people
                .replace("welcome = { name, polite", "welcome = { who, polite")
                .replace("if polite then name else", "if polite then who else")
                // A use written once for the field and the variable keeps the field.
                .replace("  { name, line }", "  { name = who, line }")
                // A call written once for the field and the caller's variable keeps the variable.
                .replace("welcome { name, polite = False }", "welcome { who = name, polite = False }"), edited["people.mz"])
            assertEquals(caller
                .replace("welcome { name, polite = True }", "welcome { who = name, polite = True }")
                .replace("p::welcome { name = \"Sam\"", "p::welcome { who = \"Sam\"")
                .replace("welcome { name = @", "welcome { who = @"), edited["caller.mz"])
        }
        // Another function's parameter of the same name: its own calls only — and a call of `welcome` in its body
        // passing it keeps `welcome`'s field.
        val again = applied(rename("people.mz", at("people.mz", "again = { name", 10), "who"))
        assertEquals(setOf("people.mz"), again.keys)
        assertEquals(people.replace("again = { name } -> welcome { name, polite", "again = { who } -> welcome { name = who, polite"), again["people.mz"])
        // A call in the function's own body passing the parameter itself: field and variable are both renamed.
        val count = applied(rename("people.mz", at("people.mz", "count = { name", 10), "who"))
        assertEquals(people.replace("count = { name: Str, n: Int } -> if n == 0 then name else count { name, n",
            "count = { who: Str, n: Int } -> if n == 0 then who else count { who, n"), count["people.mz"])
        // A function's type written out names the field too.
        val typed = applied(rename("people.mz", at("people.mz", "= { name } -> name", 4), "who"))
        assertEquals(people.replace("typed : { name: Str } -> Str = { name } -> name", "typed : { who: Str } -> Str = { who } -> who"), typed["people.mz"])
        assertEquals(caller.replace("typed { name = \"x\" }", "typed { who = \"x\" }"), typed["caller.mz"])
        // A function a block binds: its calls in that block.
        val local = applied(rename("people.mz", at("people.mz", "inner = { name", 10), "who"))
        assertEquals(people.replace("inner = { name: Str } -> name", "inner = { who: Str } -> who").replace("inner { name = \"x\" }", "inner { who = \"x\" }"), local["people.mz"])
        // The shop's `describe_user { u }`: the caller's `u` stays, passed as the renamed field.
        val shop = applied(rename("app.mz", at("app.mz", "{ u: User }", 2), "who"))
        assertEquals(app.replace("{ u: User }", "{ who: User }").replace("u.name", "who.name").replace("u.email", "who.email")
            .replace("describe_user { u }", "describe_user { who = u }"), shop["app.mz"])
    }

    @Test
    fun `renaming a parameter is refused where not every call can be found, or the new name is taken`() {
        openPeople()
        val td = server.textDocumentService
        fun prepare(file: String, pos: Position) = refusal { td.prepareRename(PrepareRenameParams(TextDocumentIdentifier(uri(file)), pos)).get(10, TimeUnit.SECONDS) }
        // Passed as a value: whoever calls it is not this project's code.
        val echo = at("people.mz", "echo = { x", 9)
        for (msg in listOf(prepare("people.mz", echo), refusal { rename("people.mz", echo, "who") })) {
            assertTrue(msg.contains("used as a value") && msg.contains("people.mz:${at("people.mz", "f = echo").line + 1}"), msg)
        }
        // A call spreading a record into its fields.
        val spread = refusal { rename("people.mz", at("people.mz", "spread_me = { name", 14), "who") }
        assertTrue(spread.contains("spreads") && spread.contains("caller.mz:${at("caller.mz", "spread_me {").line + 1}"), spread)
        // A call giving some of the fields: the rest is passed to what it returns.
        val part = refusal { rename("people.mz", at("people.mz", "part = { name", 9), "who") }
        assertTrue(part.contains("only some of its fields") && part.contains("caller.mz:${at("caller.mz", "part { n").line + 1}"), part)
        // The new name is another parameter's.
        val taken = refusal { rename("people.mz", at("people.mz", "welcome = { name", 12), "polite") }
        assertTrue(taken.contains("already a parameter of `welcome`"), taken)
    }

    @Test
    fun `renaming a parameter of an effect operation's handler renames the declared field, every handler and every call`() {
        openShop()
        val edited = applied(rename("store.mz", at("store.mz", "find = { id", 9), "key"))
        assertEquals(setOf("store.mz", "app.mz"), edited.keys)
        assertEquals(store.replace("find : { id: Int }", "find : { key: Int }")
            .replace("find = { id } -> Some { val = mk_user { id = id,", "find = { key } -> Some { val = mk_user { id = key,"), edited["store.mz"])
        assertEquals(app.replace("Repo.find { id = id }", "Repo.find { key = id }"), edited["app.mz"])
    }

    @Test
    fun `renaming a parameter of an effect operation is refused while the operation is used as a value`() {
        openShop(extra = mapOf("opvalue.mz" to "use store::{ Repo }\n\npub let finder = {} -> Repo.find"))
        val msg = refusal { rename("store.mz", at("store.mz", "find = { id", 9), "key") }
        assertTrue(msg.contains("used as a value") && msg.contains("opvalue.mz:3"), msg)
    }

    @Test
    fun `a parameter of a function the standard library declares is not renamed`() {
        openShop()
        // Open the library's module the way go to definition leads there, and rename `println`'s parameter in it.
        val def = definition("app.mz", at("app.mz", "println { msg = describe", 2)).single()
        val libText = Path.of(java.net.URI(def.uri)).toFile().readText()
        server.textDocumentService.didOpen(DidOpenTextDocumentParams(TextDocumentItem(def.uri, "mezze", 1, libText)))
        assertNotNull(client.awaitDiagnostics(def.uri, 20_000))
        val line = libText.lines()[def.range.start.line]
        val col = Regex("""\{\s*msg\s*}\s*->""").find(line)?.let { line.indexOf("msg", it.range.first) }
        assertNotNull(col, line)
        val msg = refusal {
            server.textDocumentService.rename(RenameParams(TextDocumentIdentifier(def.uri), Position(def.range.start.line, col!!), "text")).get(10, TimeUnit.SECONDS)
        }
        assertTrue(msg.contains("outside this project"), msg)
    }

    // ===== Types, constructors, fields and operations =====================

    private fun references(file: String, pos: Position): List<Pair<String, String>> =
        server.textDocumentService.references(ReferenceParams(TextDocumentIdentifier(uri(file)), pos, ReferenceContext(true)))
            .get(10, TimeUnit.SECONDS).map { fileOf(it.uri) to textAt(fileOf(it.uri), it.range) + "@" + it.range.start.line }

    @Test
    fun `renaming a type renames its declaration, every annotation naming it and every import of it, in every module`() {
        openShop()
        for (pos in listOf(at("shapes.mz", "type Shape", 5), at("app.mz", "List Shape", 5), at("app.mz", "{ Shape", 2))) {
            val edited = applied(rename(if (pos == at("shapes.mz", "type Shape", 5)) "shapes.mz" else "app.mz", pos, "Figure"))
            assertEquals(setOf("shapes.mz", "app.mz"), edited.keys)
            assertEquals(shapes.replace("Shape", "Figure"), edited["shapes.mz"])
            assertEquals(app.replace("Shape", "Figure"), edited["app.mz"])
        }
        // `User` is named by the decl, two imports, `Option User`, `{ u: User }` twice.
        val refs = references("app.mz", at("app.mz", "{ u: User }", 5))
        assertTrue(refs.all { it.second.startsWith("User@") }, "$refs")
        assertEquals(mapOf("model.mz" to 1, "store.mz" to 3, "app.mz" to 2), refs.groupingBy { it.first }.eachCount(), "$refs")
    }

    @Test
    fun `renaming a type is refused where the new name is taken, or where its import also imports something else of the name`() {
        openShop()
        assertTrue(refusal { rename("shapes.mz", at("shapes.mz", "type Shape", 5), "User") }.contains("already a name"))
        assertTrue(refusal { rename("shapes.mz", at("shapes.mz", "type Shape", 5), "Int") }.contains("built-in"))
        // `use store::{ Repo, MemRepo }` brings in the type MemRepo AND the performer MemRepo: renaming the type
        // there would take the performer's import with it.
        val msg = refusal { rename("store.mz", at("store.mz", "type MemRepo", 5), "Memory") }
        assertTrue(msg.contains("performer") && msg.contains("MemRepo"), msg)
    }

    @Test
    fun `renaming a constructor renames its declaration, each construction and each pattern`() {
        openShop()
        for ((file, pos) in listOf("app.mz" to at("app.mz", "Suspended {", 0), "model.mz" to at("model.mz", "Suspended { reason }", 1), "model.mz" to at("model.mz", "Suspended { reason: Str }", 3))) {
            val edited = applied(rename(file, pos, "Banned"))
            assertEquals(setOf("model.mz", "app.mz"), edited.keys)
            assertEquals(model.replace("Suspended", "Banned"), edited["model.mz"])
            assertEquals(app.replace("Suspended", "Banned"), edited["app.mz"])
        }
        assertTrue(refusal { rename("app.mz", at("app.mz", "Suspended {", 0), "Deleted") }.contains("already a name"))
    }

    @Test
    fun `renaming a constructor's field renames it where declared, given and matched — a field written once keeps its variable`() {
        openShop()
        val edited = applied(rename("app.mz", at("app.mz", "Circle { r", 9), "radius"))
        assertEquals(setOf("shapes.mz", "app.mz"), edited.keys)
        assertEquals(shapes.replace("Circle { r: Int }", "Circle { radius: Int }").replace("Circle { r } ->", "Circle { radius = r } ->"), edited["shapes.mz"])
        assertEquals(app.replace("Circle { r = 2 }", "Circle { radius = 2 }"), edited["app.mz"])
        // From the declaration, and from the pattern that binds it.
        val fromDecl = applied(rename("model.mz", at("model.mz", "reason: Str", 0), "cause"))
        assertEquals(model.replace("reason: Str", "cause: Str").replace("Suspended { reason } ->", "Suspended { cause = reason } ->"), fromDecl["model.mz"])
        assertEquals(app.replace("reason = \"spam\"", "cause = \"spam\""), fromDecl["app.mz"])
        assertTrue(refusal { rename("shapes.mz", at("shapes.mz", "w: Int", 0), "h") }.contains("`Rect` already has a field `h`"))
    }

    @Test
    fun `renaming a record type's field is refused while a record no type names has the same fields`() {
        openShop()
        // `name_of` reads `r.name` off any record with a `name` — a User or not: no type names it.
        val msg = refusal { rename("app.mz", at("app.mz", "u.name", 2), "full_name") }
        assertTrue(msg.contains("text.mz:5") && msg.contains("structural"), msg)
        // The field of the type, wherever the checker gave it that type: through a pattern too, and in the record
        // `mk_user` builds, which the checker typed as a User.
        val refs = references("app.mz", at("app.mz", "val.name", 4))
        assertEquals(listOf("model.mz" to "name@${at("model.mz", "name: Str").line}", "app.mz" to "name@${at("app.mz", "u.name").line}",
            "app.mz" to "name@${at("app.mz", "val.name").line}", "model.mz" to "name@${at("model.mz", "name = name").line}"), refs, "$refs")
    }

    @Test
    fun `renaming a record type's field renames it in the declaration, in each record of that type and in each read`() {
        openShop()
        val edited = applied(rename("model.mz", at("model.mz", "email: Str", 0), "mail"))
        assertEquals(setOf("model.mz", "app.mz"), edited.keys)
        assertEquals(model.replace("email", "mail"), edited["model.mz"])
        assertEquals(app.replace("u.email", "u.mail"), edited["app.mz"])
        assertTrue(refusal { rename("model.mz", at("model.mz", "email: Str", 0), "id") }.contains("`User` already has a field `id`"))
    }

    @Test
    fun `renaming an effect operation renames its declaration, each handler of it and each call`() {
        openShop()
        for ((file, pos) in listOf("app.mz" to at("app.mz", "Repo.find", 5), "store.mz" to at("store.mz", "find :", 0), "store.mz" to at("store.mz", "find =", 0))) {
            val edited = applied(rename(file, pos, "fetch"))
            assertEquals(setOf("store.mz", "app.mz"), edited.keys)
            assertEquals(store.replace("find", "fetch"), edited["store.mz"])
            assertEquals(app.replace("Repo.find", "Repo.fetch"), edited["app.mz"])
        }
        assertTrue(refusal { rename("app.mz", at("app.mz", "Repo.find", 5), "save") }.contains("already has an operation"))
    }

    @Test
    fun `renaming an ability operation renames its declaration, each impl of it and each method call`() {
        openShop()
        val edited = applied(rename("shapes.mz", at("shapes.mz", "x.describe", 2), "explain"))
        assertEquals(setOf("shapes.mz"), edited.keys)
        assertEquals(shapes.replace("describe", "explain"), edited["shapes.mz"])
        val refs = references("shapes.mz", at("shapes.mz", "describe :", 0))
        assertEquals(3, refs.size, "$refs")
    }

    @Test
    fun `a name declared in the standard library is not renamed — a type, a constructor, an operation`() {
        openShop()
        assertTrue(refusal { rename("app.mz", at("app.mz", "List Shape", 0), "Seq2") }.isNotEmpty())
        assertTrue(refusal { rename("app.mz", at("app.mz", "Some { val }", 0), "Just") }.isNotEmpty())
    }

    @Test
    fun `go to definition of a field read through a pattern's binding reaches the field in its declared type`() {
        openShop()
        val l = definition("app.mz", at("app.mz", "val.name", 4)).single()
        assertEquals("model.mz", fileOf(l.uri))
        assertEquals("name", textAt("model.mz", l.range))
        assertEquals(at("model.mz", "pub type User").line, l.range.start.line)
    }

    @Test
    fun `hover on a constructor says its payload and type wherever it is written`() {
        openShop()
        fun hover(file: String, pos: Position): String = server.textDocumentService.hover(HoverParams(TextDocumentIdentifier(uri(file)), pos))
            .get(10, TimeUnit.SECONDS)!!.contents.right.value
        val sig = "Suspended { reason: Str } : Status"
        for ((file, pos) in listOf("app.mz" to at("app.mz", "Suspended {", 1), "model.mz" to at("model.mz", "Suspended { reason }", 1),
                "model.mz" to at("model.mz", "Suspended { reason: Str }", 1))) {
            val h = hover(file, pos)
            assertTrue(h.contains(sig), "$file $pos: $h")
        }
        assertTrue(hover("app.mz", at("app.mz", "Circle { r = 2", 1)).contains("Circle { r: Int } : Shape"))
    }

    @Test
    fun `completion names a performer as the handler of its effect, not as a value of any type`() {
        openShop()
        val items = completions("app.mz", at("app.mz", "perform Console", 8))
        val console = items.filter { it.label == "Console" }
        assertTrue(console.isNotEmpty(), items.map { it.label }.toString())
        for (c in console) {
            assertEquals(CompletionItemKind.Class, c.kind, "$c")
            assertEquals("performer of effect Log", c.detail, "$c")
        }
        val memRepo = items.filter { it.label == "MemRepo" }
        assertTrue(memRepo.any { it.kind == CompletionItemKind.Class && it.detail == "performer of effect Repo" }, "$memRepo")
        assertTrue(memRepo.none { it.detail == "'a" || it.kind == CompletionItemKind.Function }, "$memRepo")
        // A type is a type, an effect an effect: not their own names again.
        assertEquals("type", items.single { it.label == "User" }.detail)
        assertEquals("effect", items.single { it.label == "Repo" }.detail)
    }

    @Test
    fun `go to definition of standard library items lands in one copy of the library — the running toolchain's`() {
        openShop()
        val defs = listOf(at("app.mz", "list::fold_left", 8), at("app.mz", "println { msg = describe", 2), at("app.mz", "Console in", 2))
            .map { definition("app.mz", it).single() }
        val roots = defs.map { it.uri.substringBefore("std/") }.toSet()
        assertEquals(1, roots.size, defs.map { it.uri }.toString())
        // The copy whose lines are the ones the checker read: each lands on its name.
        val texts = defs.map { d -> Path.of(java.net.URI(d.uri)).toFile().readLines()[d.range.start.line] }
        assertTrue(texts[0].contains("fold_left") && texts[1].contains("println") && texts[2].contains("Console"), "$texts")
    }

    // ===== Text sync ======================================================

    @Test
    fun `the server takes incremental changes — several in one notification, each on the text the one before left`() {
        openShop()
        assertEquals(TextDocumentSyncKind.Incremental, initResult.capabilities.textDocumentSync.left)
        fun change(sl: Int, sc: Int, el: Int, ec: Int, t: String) = TextDocumentContentChangeEvent(Range(Position(sl, sc), Position(el, ec)), t)
        val shoutLine = "pub let shout = { s: Str } -> s"
        server.textDocumentService.didChange(DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri("util/text.mz"), 2), listOf(
            // A doc comment above `shout`, holding a character of two UTF-16 units.
            change(0, 0, 0, 0, "## 😀 says it loud\n"),
            // `loud` is at UTF-16 column 14 of that new line (13 in code points).
            change(0, 14, 0, 18, "LOUD"),
            // The body of `shout`, now on line 1.
            change(1, shoutLine.length - 1, 1, shoutLine.length, "\"${'$'}(s)!\""),
            // Join the blank line after it: from the end of line 1 to the start of line 3.
            change(1, shoutLine.length - 1 + "\"${'$'}(s)!\"".length, 3, 0, "\n"),
        )))
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline && client.diagnostics.none { it.uri == uri("util/text.mz") && it.version == 2 }) Thread.sleep(50)
        val diags = client.diagnostics.last { it.uri == uri("util/text.mz") && it.version == 2 }.diagnostics
        assertEquals(emptyList<String>(), diags.filter { it.severity == DiagnosticSeverity.Error }.map { it.message })
        // The comment reads as written, and documents `shout`; `greet` is on line 2.
        val hover = server.textDocumentService.hover(HoverParams(TextDocumentIdentifier(uri("util/text.mz")), Position(1, 10))).get(10, TimeUnit.SECONDS)!!.contents.right.value
        assertTrue(hover.contains("says it LOUD") && !hover.contains("loud"), hover)
        val greet = definition("app.mz", at("app.mz", "t::greet", 4)).single()
        assertEquals(2, greet.range.start.line)
    }

    @Test
    fun `an incremental change counts lines by any line break and clamps a position past its line`() {
        fun change(sl: Int, sc: Int, el: Int, ec: Int, t: String) = TextDocumentContentChangeEvent(Range(Position(sl, sc), Position(el, ec)), t)
        assertEquals("a\r\nXc\rd", applyContentChanges("a\r\nbc\rd", listOf(change(1, 0, 1, 1, "X"))))
        assertEquals("a\r\nbc\rdZ", applyContentChanges("a\r\nbc\rd", listOf(change(2, 0, 2, 0, ""), change(2, 9, 2, 9, "Z"))))
        assertEquals("a\nb!", applyContentChanges("a\nb", listOf(change(7, 0, 7, 0, "!"))))
        assertEquals("whole", applyContentChanges("a\nb", listOf(change(0, 0, 0, 1, "x"), TextDocumentContentChangeEvent("whole"))))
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
