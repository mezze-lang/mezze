package com.mezze.language.typechecker

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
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
 * What a failed import says: which name or which segment of the path is wrong,
 * exactly where, and what is there instead — the closest names the module does
 * export, the module that exports the name if another does, the folder's other
 * modules, and the `use` that would work. Every case imports a real module: the
 * stdlib's, or one of a real project's (`Mezze.toml` + `src/`).
 */
class ImportDiagnosticsTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() { TypeChecker.clearCache(); ModuleResolver.clearCache() }
    @AfterEach fun tearDown() { TypeChecker.clearCache(); ModuleResolver.clearCache() }

    /** A project with a library module, a nested one, and [app] as `src/app.mz`. */
    private fun project(): Path {
        val root = Files.createDirectories(dir.resolve("proj"))
        Files.writeString(root.resolve("Mezze.toml"), "[package]\nname = \"proj\"\nversion = \"0.1.0\"\n")
        Files.createDirectories(root.resolve("src/util"))
        Files.writeString(root.resolve("src/lib.mz"), """
            pub let double = { x: Int } -> x * 2
            pub let triple = { x: Int } -> x * 3
            let secret = { x: Int } -> x
            pub type Shape = | Circle { r: Int }, Square { s: Int } |
            type Hidden = { a: Int }
        """.trimIndent())
        Files.writeString(root.resolve("src/util/strings.mz"), "pub let shout = { s: Str } -> s\npub let whisper = { s: Str } -> s\n")
        Files.writeString(root.resolve("src/util/numbers.mz"), "pub let doubled = { n: Int } -> n * 2\n")
        return root
    }

    /** The diagnostics of checking [app] as `src/app.mz` of [root] (or as a file of [dir] with no project). */
    private fun errorsOf(app: String, root: Path? = null): List<TypeChecker.TypeCheckError> {
        val at = root?.resolve("src") ?: dir
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app.trimIndent(), "app.mz"), at, enablePrelude = true)
        return (r as? TypeChecker.TypeCheckResult.Failure)?.errors ?: emptyList()
    }

    private fun only(code: ErrorCode, errors: List<TypeChecker.TypeCheckError>): TypeChecker.TypeCheckError {
        val of = errors.filter { it.code == code }
        assertEquals(1, of.size, "one $code, got: ${errors.map { "${it.code}: ${it.message}" }}")
        return of.single()
    }

    private fun span(e: TypeChecker.TypeCheckError) = e.loc?.let { "${it.startLine}:${it.startCol}-${it.endLine}:${it.endCol}" }

    // ── a name in the `{ … }` list ──────────────────────────────────────────

    @Test
    fun `a misspelled value names the closest exports, kinds and all, at the name`() {
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::effects::log::{ printn }\n\nlet main = {} -> 1"))
        assertEquals("'printn' is not found in module 'std::effects::log'. Did you mean 'print' or 'println'?", e.message)
        assertEquals(listOf("closest names std::effects::log exports: `print` (value), `println` (value)"), e.hints)
        assertEquals("1:26-1:31", span(e))
        assertEquals(listOf("print", "println"), (e.fixHints.single() as FixHint.Rename).candidates)
    }

    @Test
    fun `case is no obstacle, and a tag is never offered`() {
        // `Print` is a LogLevel tag: a tag belongs to no module and cannot be imported.
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::effects::log::{ PrintLn }\n\nlet main = {} -> 1"))
        assertEquals("'PrintLn' is not found in module 'std::effects::log'. Did you mean 'println' or 'print'?", e.message)
    }

    @Test
    fun `a misspelled type and a misspelled effect are suggested as what they are`() {
        val type = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::effects::log::{ LogLevl }\n\nlet main = {} -> 1"))
        assertEquals("'LogLevl' is not found in module 'std::effects::log'. Did you mean 'LogLevel'?", type.message)
        assertEquals(listOf("closest names std::effects::log exports: `LogLevel` (type)"), type.hints)
        val effect = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::effects::log::{ Lgo }\n\nlet main = {} -> 1"))
        assertEquals("'Lgo' is not found in module 'std::effects::log'. Did you mean 'Log'?", effect.message)
        assertEquals(listOf("closest names std::effects::log exports: `Log` (effect)"), effect.hints)
    }

    @Test
    fun `a name another module exports says which, and the use that imports it`() {
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::collections::seq::{ println }\n\nlet main = {} -> 1"))
        assertEquals("'println' is not found in module 'std::collections::seq'. It is exported by 'std::effects::log'", e.message)
        assertEquals(listOf("`println` is a value exported by std::effects::log: `use std::effects::log::{ println }`"), e.hints)
    }

    @Test
    fun `a project module's name another project module exports`() {
        val root = project()
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use util::strings::{ double }\n\nlet main = {} -> 1", root))
        assertEquals("'double' is not found in module 'util::strings'. It is exported by 'lib'", e.message)
        assertEquals(listOf("`double` is a value exported by lib: `use lib::{ double }`"), e.hints)
    }

    @Test
    fun `a misspelled project type`() {
        val root = project()
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use lib::{ Shap }\n\nlet main = {} -> 1", root))
        assertEquals("'Shap' is not found in module 'lib'. Did you mean 'Shape'?", e.message)
        assertEquals("1:12-1:15", span(e))
    }

    @Test
    fun `a name the module keeps private says where it is declared`() {
        val root = project()
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use lib::{ secret }\n\nlet main = {} -> 1", root))
        assertEquals("'secret' exists in module 'lib' but is not public (declared at src/lib.mz:3). Add 'pub' to export it.", e.message)
        assertEquals(listOf("write `pub let secret` at src/lib.mz:3 to export it"), e.hints)
        val t = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use lib::{ Hidden }\n\nlet main = {} -> 1", root))
        assertEquals(listOf("write `pub type Hidden` at src/lib.mz:5 to export it"), t.hints)
    }

    @Test
    fun `an aliased name is pointed at, and renamed, without its alias`() {
        val e = only(ErrorCode.M0803_NOT_EXPORTED, errorsOf("use std::effects::log::{ printn as p }\n\nlet main = {} -> 1"))
        assertEquals("1:26-1:31", span(e))
        assertEquals(Loc(e.loc!!.file, 1, 26, 1, 31), (e.fixHints.single() as FixHint.Rename).loc)
    }

    // ── the module path ─────────────────────────────────────────────────────

    @Test
    fun `a misspelled folder is named, with its siblings and the path that resolves`() {
        val e = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use std::colections::seq::{ map }\n\nlet main = {} -> 1"))
        assertEquals("Module not found: std::colections::seq — 'std' has no module or folder 'colections'. Did you mean 'std::collections::seq'?", e.message)
        assertEquals("1:10-1:19", span(e))
        assertEquals("did you mean `std::collections::seq`?", e.hints[0])
        assertTrue(e.hints[1].startsWith("`std` contains: abilities, bool, char, "), e.hints[1])
        assertTrue("collections" in e.hints[1], e.hints[1])
        assertEquals(listOf("collections"), (e.fixHints.single() as FixHint.Rename).candidates)
    }

    @Test
    fun `a misspelled leaf module`() {
        val e = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use std::collections::sqe\n\nlet main = {} -> 1"))
        assertEquals("Module not found: std::collections::sqe — 'std::collections' has no module or folder 'sqe'. Did you mean 'std::collections::seq'?", e.message)
        assertEquals("1:23-1:25", span(e))
        assertTrue(e.hints[1].startsWith("`std::collections` contains: buffer, bytes, deque, iter, list, map, "), e.hints[1])
    }

    @Test
    fun `a project folder and a project module, misspelled`() {
        val root = project()
        val folder = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use utl::strings::{ shout }\n\nlet main = {} -> 1", root))
        assertEquals("Module not found: utl::strings — there is no top-level module or folder 'utl'. Did you mean 'util::strings'?", folder.message)
        assertEquals("1:5-1:7", span(folder))
        val module = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use util::strngs::{ shout }\n\nlet main = {} -> 1", root))
        assertEquals("Module not found: util::strngs — 'util' has no module or folder 'strngs'. Did you mean 'util::strings'?", module.message)
        assertEquals("`util` contains: numbers, strings", module.hints[1])
        val top = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use libb::{ double }\n\nlet main = {} -> 1", root))
        assertEquals("Module not found: libb — there is no top-level module or folder 'libb'. Did you mean 'lib'?", top.message)
    }

    @Test
    fun `a folder of modules written as a module names its modules`() {
        val e = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use std::collections\n\nlet main = {} -> 1"))
        assertEquals("Module not found: std::collections — it is a folder of modules, not a module. Import one of its modules, e.g. `use std::collections::buffer`", e.message)
        assertEquals("1:10-1:20", span(e))
        assertTrue(e.hints[0].startsWith("`std::collections` contains: buffer, bytes, deque, "), e.hints[0])
    }

    @Test
    fun `a type or value written as a module path says how to import it`() {
        val type = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use std::effects::log::LogLevel\n\nlet main = {} -> 1"))
        assertEquals("Module not found: std::effects::log::LogLevel. 'LogLevel' is a type in module 'std::effects::log', not a module: import it with `use std::effects::log::{ LogLevel }`", type.message)
        assertEquals("1:24-1:31", span(type))
        val fix = type.fixHints.single() as FixHint.Rename
        assertEquals(listOf("use std::effects::log::{ LogLevel }"), fix.candidates)
        assertEquals("1:1-1:31", "${fix.loc.startLine}:${fix.loc.startCol}-${fix.loc.endLine}:${fix.loc.endCol}")
        val value = only(ErrorCode.M0801_MODULE_NOT_FOUND, errorsOf("use std::effects::log::println\n\nlet main = {} -> 1"))
        assertEquals("Module not found: std::effects::log::println. 'println' is a value in module 'std::effects::log', not a module: import it with `use std::effects::log::{ println }`", value.message)
    }

    // ── a name used without its import ──────────────────────────────────────

    @Test
    fun `an unimported name is added to the use of its module the file already has`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("use std::effects::log::{ info }\n\nlet a = {} -> info { msg = \"a\" }\nlet b = {} -> warn { msg = \"b\" }"))
        assertTrue(e.message.contains("'warn' is exported from std::effects::log — add it to the existing import: `use std::effects::log::{ info, warn }`"), e.message)
        val import = e.fixHints.filterIsInstance<FixHint.Import>().single()
        assertEquals("warn", import.name)
        assertEquals(listOf("std::effects::log"), import.candidateModules)
    }

    /**
     * `return` is no keyword, but `std::effects::early_return` exports a `return` function over its `Return` effect.
     * Used without the import it read "Did you mean to call an effect operation? Use: Return.return" — the import the
     * name was written for went unsaid.
     */
    @Test
    fun `an effect operation a module exports as a function names the import first`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let f = { a: Int } -> return { val = a }"))
        assertTrue(e.message.contains("std::effects::early_return") && e.message.contains("`use std::effects::early_return::{ return }`"), e.message)
        assertTrue(!e.message.contains("Did you mean to call an effect operation"), "the import comes first: ${e.message}")
        // …and the operation is the alternative, as `mez check` says it. (Until every stdlib effect was known by name
        // without a snapshot, a test never saw `Return` here, and passed on the plain "is exported from" text.)
        assertTrue(e.message.contains("It performs the `Return` effect") && e.message.contains("`Return.return`"), e.message)
        val import = e.fixHints.filterIsInstance<FixHint.Import>().single()
        assertEquals("return", import.name)
        assertEquals("std::effects::early_return", import.candidateModules.first())
    }

    /**
     * `return` alone — at the end of a `do` block's line, on a line of its own, as an `if` branch — with nothing named
     * `return` imported, is another language's keyword: the parser's P0139 for `return x`, word for word, not
     * "Undefined variable: return". Imported, it is early_return's function and works.
     */
    @Test
    fun `a bare return is the return keyword Mezze does not have, unless it is imported`() {
        for (src in listOf(
            "let f = { y: Int } -> do\n  let a = y\n  return\n",
            "let f = { y: Int } -> do\n  let a = y\n  return\n  a\n",
            "let f = { y: Int } -> if y > 1 then return else 2\n",
        )) {
            val errors = errorsOf(src)
            val e = only(ErrorCode.P0139_NOT_MEZZE_SYNTAX, errors)
            assertEquals(com.mezze.language.parsedast.diagnostics.ForeignSyntax.RETURN_MESSAGE, e.message)
            assertEquals(listOf(com.mezze.language.parsedast.diagnostics.ForeignSyntax.returnHint(null)), e.hints)
            assertTrue(errors.none { it.code == ErrorCode.V0702_UNDEFINED_VARIABLE }, errors.map { it.message }.toString())
            assertEquals("std::effects::early_return", e.fixHints.filterIsInstance<FixHint.Import>().single().candidateModules.first())
        }
        val imported = errorsOf(
            "use std::effects::early_return::{ return, EarlyReturn }\n" +
                "let f = { y: Int } -> perform EarlyReturn in do\n  if y > 1 then return { val = 0 } else {}\n  y\n",
        )
        assertTrue(imported.isEmpty(), imported.map { "${it.code}: ${it.message}" }.toString())
    }

    /** A stdlib effect written with no import is an effect not imported — as `mez check` says, not an undefined name. */
    @Test
    fun `a stdlib effect written without its import is an effect not imported`() {
        val e = only(ErrorCode.V0505_EFFECT_NOT_DEFINED, errorsOf("let f = {} -> Return.return { val = 1 }"))
        assertEquals("Effect 'Return' is not defined or not imported. Did you forget to import it with 'use'?", e.message)
    }

    @Test
    fun `an unimported name reached through a whole-module use`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("use std::effects::log\n\nlet b = {} -> warn { msg = \"b\" }"))
        assertTrue(e.message.contains("'warn' is exported from std::effects::log — it is reachable through your `use std::effects::log` as `log::warn`"), e.message)
    }

    @Test
    fun `an unimported project value names the project module that exports it`() {
        val root = project()
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("use lib::{ double }\n\nlet a = {} -> double { x = 1 }\nlet main = {} -> shout { s = \"x\" }", root))
        assertTrue(e.message.contains("'shout' is exported from util::strings — try `use util::strings::{ shout }`"), e.message)
        assertEquals(listOf("util::strings"), e.fixHints.filterIsInstance<FixHint.Import>().single().candidateModules)
    }

    @Test
    fun `a qualified name whose module is not imported names the use that brings it`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let main = {} -> seq::first { xs = [1] }"))
        assertTrue(e.message.contains("'seq' is not imported here; 'first' is exported from std::collections::seq — add `use std::collections::seq`"), e.message)
    }

    // ── a type, ability or effect named without its import ──────────────────

    @Test
    fun `a misspelled stdlib type, ability and effect are suggested`() {
        val type = only(ErrorCode.T0213_UNKNOWN_TYPE, errorsOf("let f : { l: LogLevl } -> Int = { l } -> 1"))
        assertEquals("unknown type: 'LogLevl' — no declaration, import, or builtin defines it. Did you mean 'LogLevel'?", type.message)
        val ability = only(ErrorCode.V0401_ABILITY_NOT_DEFINED, errorsOf("let f : { x: 'a } with Inspct 'a -> Str = { x } -> \"s\""))
        assertEquals("Ability 'Inspct' referenced in 'with' constraint is not defined or not imported. Did you mean 'Inspect'?", ability.message)
        val effect = only(ErrorCode.V0505_EFFECT_NOT_DEFINED, errorsOf("let f : {} -> {} <Lgo> = {} -> {}"))
        assertEquals("Effect `Lgo` is not defined or not imported. Did you mean `Log`?", effect.message)
    }
}
