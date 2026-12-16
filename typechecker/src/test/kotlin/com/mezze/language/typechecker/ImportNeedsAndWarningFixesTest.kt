package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * What an import needs and what a warning offers:
 *  - a name a module only RE-EXPORTS (`pub use`) is suggested from that module, the one its users import;
 *  - importing a built-in (`Option`, `Some`) says it is built in, and importing a prelude ability says it is needless;
 *  - a clash with a project module's declaration names the module by its path, the file being where it is;
 *  - a type named like a built-in says where the built-in comes from;
 *  - a warning carries its hints and fixes, as an error does, and they survive being kept in the store.
 * Every case imports real modules: the stdlib's, or a real project's (`Mezze.toml` + `src/`).
 */
class ImportNeedsAndWarningFixesTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() { TypeChecker.clearCache(); ModuleResolver.clearCache() }
    @AfterEach fun tearDown() { TypeChecker.clearCache(); ModuleResolver.clearCache() }

    private fun project(files: Map<String, String>): Path {
        val root = Files.createDirectories(dir.resolve("proj"))
        Files.writeString(root.resolve("Mezze.toml"), "[package]\nname = \"proj\"\nversion = \"0.1.0\"\n")
        for ((name, text) in files) {
            val f = root.resolve("src").resolve(name)
            Files.createDirectories(f.parent)
            Files.writeString(f, text.trimIndent() + "\n")
        }
        return root
    }

    private fun check(app: String, root: Path? = null): TypeChecker.TypeCheckResult {
        val at = root?.resolve("src") ?: dir
        return TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app.trimIndent(), "app.mz"), at, enablePrelude = true)
    }

    private fun errorsOf(app: String, root: Path? = null) = (check(app, root) as? TypeChecker.TypeCheckResult.Failure)?.errors ?: emptyList()

    private fun warningsOf(app: String, root: Path? = null) = when (val r = check(app, root)) {
        is TypeChecker.TypeCheckResult.Success -> r.warnings
        is TypeChecker.TypeCheckResult.Failure -> r.warnings
    }

    private fun only(code: ErrorCode, errors: List<TypeChecker.TypeCheckError>): TypeChecker.TypeCheckError {
        val of = errors.filter { it.code == code }
        assertEquals(1, of.size, "one $code, got: ${errors.map { "${it.code}: ${it.message}" }}")
        return of.single()
    }

    private fun span(l: com.mezze.language.parsedast.Loc?) = l?.let { "${it.startLine}:${it.startCol}-${it.endLine}:${it.endCol}" }

    // ── re-exports are suggested ───────────────────────────────────────────

    @Test
    fun `a value only a facade re-exports is suggested from the facade`() {
        val root = project(mapOf(
            "inner.mz" to "pub let greet = { name: Str } -> name",
            "facade.mz" to "pub use inner::{ greet as hello }",
        ))
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let main = {} -> hello { name = \"x\" }", root))
        assertTrue(e.message.contains("'hello' is exported from facade"), e.message)
    }

    @Test
    fun `a stdlib ability a module re-exports is offered from it too`() {
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::collections::seq::{ ToQuery }\n\nlet main = {} -> 1"))
        assertTrue(e.hints.any { "exported by std::effects::http" in it }, e.hints.toString())
        assertTrue(e.hints.any { "exported by std::codec::query" in it }, e.hints.toString())
    }

    // ── built-ins and the prelude need no import ────────────────────────────

    @Test
    fun `importing a built-in type says it is built in, and removing the import fixes it`() {
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::option::{ Option }\n\nlet main = {} -> 1"))
        assertTrue(e.message.startsWith("`Option` is built in and always in scope; no import is needed"), e.message)
        assertEquals("1:20-1:25", span(e.loc))
        val fix = e.fixHints.single() as FixHint.RemoveRange
        assertEquals("1:1-1:27", span(fix.loc), "the whole `use`: it imports nothing else")
    }

    @Test
    fun `a built-in written as a module path says the same`() {
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::option::Option\n\nlet main = {} -> 1"))
        assertTrue(e.message.startsWith("`Option` is built in and always in scope; no import is needed"), e.message)
    }

    @Test
    fun `a built-in constructor among other imports is removed with its comma`() {
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::result::{ Ok, map }\n\nlet main = {} -> map { r = Ok { val = 1 }, f = { val } -> val }"))
        assertTrue(e.message.contains("a constructor of the built-in `Result`"), e.message)
        assertEquals("1:20-1:23", span((e.fixHints.single() as FixHint.RemoveRange).loc), "`Ok, `")
    }

    @Test
    fun `importing a prelude ability is an unnecessary import, with its fix`() {
        val w = warningsOf("use std::abilities::compare::{ Eq }\n\nlet same : { a: 'a, b: 'a } with Eq 'a -> Bool = { a, b } -> a == b")
            .single { it.code == WarningCode.W0105_UNNECESSARY_IMPORT }
        assertTrue(w.message.startsWith("Unnecessary import: `Eq` is the standard library's ability (std::abilities::compare), always in scope through the prelude"), w.message)
        assertEquals("1:1-1:35", span((w.fixHints.single() as FixHint.RemoveRange).loc))
    }

    // ── messages name modules, not files ────────────────────────────────────

    @Test
    fun `a clash with a project module's type names the module, with its file as where`() {
        val root = project(mapOf("shapes.mz" to "pub type Box = { w: Int }"))
        val e = only(ErrorCode.V0701_DUPLICATE_DECLARATION, errorsOf("use shapes::{ Box }\n\nability Box for 'a where {\n  foo: { it: 'a } -> Int\n}\nlet main = {} -> 1", root))
        assertTrue(e.message.contains("`Box` is already the type `Box` imported from `shapes` ("), e.message)
        assertTrue(e.message.contains("shapes.mz:1)"), e.message)
        assertTrue(!e.message.contains("imported from src/"), e.message)
    }

    @Test
    fun `a type named as a built-in says where the built-in comes from, and suggests a name`() {
        val e = only(ErrorCode.V0701_DUPLICATE_DECLARATION, errorsOf("type Option = | Yes, No |\nlet main = {} -> 1"))
        assertTrue(e.message.startsWith("Cannot declare a type named `Option`: `Option` is a built-in type (part of the language, always in scope; its functions are in std::option)."), e.message)
        assertEquals(listOf("give the type another name, such as `MyOption`"), e.hints)
    }

    // ── warnings carry hints and fixes ──────────────────────────────────────

    @Test
    fun `an unused import's fix removes the item with its separator`() {
        val w = warningsOf("use std::effects::log::{ Console, println }\n\nlet main = {} -> perform Console in 1")
            .single { it.code == WarningCode.W0102_UNUSED_IMPORT }
        val fix = w.fixHints.single() as FixHint.RemoveRange
        assertEquals("1:33-1:41", span(fix.loc), "`, println`")
    }

    @Test
    fun `an unused let's fix removes the binding and keeps its expression, a pattern's writes _`() {
        val ws = warningsOf("let main = {} -> do\n  let unused = 3\n  match [1, 2] is\n    [a, b] -> b\n    _ -> 0")
        val let = ws.single { it.code == WarningCode.W0101_UNUSED_VARIABLE }
        assertEquals("2:3-2:15", span((let.fixHints.single() as FixHint.RemoveRange).loc), "`let unused = `")
        val pat = ws.single { it.code == WarningCode.W0104_UNUSED_PATTERN_BINDING }
        assertEquals(listOf("_"), (pat.fixHints.single() as FixHint.Rename).candidates)
        assertEquals("4:6-4:6", span(pat.fixHints.single().loc))
    }

    @Test
    fun `an incomplete imported module's warning says where its errors are`() {
        val root = project(mapOf("price.mz" to "pub let price = { n: Int } -> n * 2\npub let bad = { n: Int } -> n + \"x\""))
        val w = warningsOf("use price::{ price }\n\nlet main = {} -> price { n = 2 }", root)
            .single { it.code == WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE }
        val hint = w.hints.single()
        assertTrue(hint.contains("`price`") && hint.contains("price.mz:2:"), hint)
    }

    @Test
    fun `a warning's hints and fixes survive its kept row`() {
        val loc = com.mezze.language.parsedast.Loc("app.mz", 1, 3, 1, 9)
        val w = TypeChecker.TypeCheckWarning("m", loc, WarningCode.W0102_UNUSED_IMPORT, listOf("a hint"),
            listOf(FixHint.RemoveRange(loc, "Remove it"), FixHint.Rename(loc, listOf("_"))))
        val rows = com.mezze.language.typechecker.module.CheckedModuleCache.rowsOf(listOf(w), "app.mz")
        val back = com.mezze.language.typechecker.module.CheckedModuleCache.warningsOf(
            com.mezze.language.store.WarningRows.decode(com.mezze.language.store.WarningRows.encode(rows)), "app.mz").single()
        assertEquals(w, back)
        assertEquals(w.fixHints, back.fixHints)
    }
}
