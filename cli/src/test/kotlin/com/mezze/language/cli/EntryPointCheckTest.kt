package com.mezze.language.cli

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.cli.commands.EntryPointCheck
import com.mezze.language.langservice.diagnostics.EntryPointRule
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * Regression for the path that `mez dev` / `mez exec` exercise:
 *   parse -> typecheck -> grab main TypedLetDecl -> EntryPointCheck.check.
 *
 * The typechecker can resolve nested `perform Console in perform SystemStdin
 * in do { ... }` cleanly (see ImportedPerformerTest), but the value the
 * typechecker stores on the let-decl is what EntryPointCheck inspects — if
 * that differs from the externally-visible inferred type, the CLI rejects
 * a program the typechecker considers fine.
 */
class EntryPointCheckTest {

    /** Every top-level `let` the module typechecks to — what the CLI hands the rule. */
    private fun typedDecls(source: String): List<TypedLetDecl> {
        val parsedModule = MezzeParser().parseParsedModule(source, "test.mz")
        val result = TypeChecker().checkParsedModule(parsedModule, Paths.get("."), currentModulePath = null)
        val success = result as? TypeChecker.TypeCheckResult.Success
            ?: error("typecheck failed: ${(result as TypeChecker.TypeCheckResult.Failure).errors.joinToString { it.message }}")
        return (success.typedModule ?: error("typedModule is null")).decls.filterIsInstance<TypedLetDecl>()
    }

    private fun checkMain(source: String): EntryPointRule.Result {
        val parser = MezzeParser()
        val parsedModule = parser.parseParsedModule(source, "test.mz")
        val typeChecker = TypeChecker()
        val result = typeChecker.checkParsedModule(parsedModule, Paths.get("."), currentModulePath = null)
        val success = result as? TypeChecker.TypeCheckResult.Success
            ?: error("typecheck failed: ${(result as TypeChecker.TypeCheckResult.Failure).errors.joinToString { it.message }}")
        val typedModule = success.typedModule
            ?: error("typedModule is null")
        val main = typedModule.decls
            .filterIsInstance<TypedLetDecl>()
            .find { it.name == "main" }
            ?: error("no `main` decl found")
        return EntryPointRule.check(main)
    }

    @Test
    fun `main with println under perform Console is accepted`() {
        val source = """
            use std::effects::log::{println, Console}

            let main = {} -> perform Console in do
                println { msg = "hi" }
        """.trimIndent()

        val result = checkMain(source)
        assertEquals(EntryPointRule.Result.Ok, result,
            "expected Ok, got: ${EntryPointRule.errorMessage(result, "main")}")
    }

    @Test
    fun `main with read_line under perform SystemStdin inside Console is accepted`() {
        // Reproduces the `mez dev` smoke-test failure.
        val source = """
            use std::effects::log::{println, Console}
            use std::effects::stdin::{SystemStdin, read_line}

            let main = {} -> perform Console in perform SystemStdin in do
                let line = read_line {}
                println { msg = "done" }
        """.trimIndent()

        val result = checkMain(source)
        val msg = EntryPointRule.errorMessage(result, "main")
        assertEquals(EntryPointRule.Result.Ok, result,
            "expected Ok, got error: $msg")
        assertNull(msg)
    }

    @Test
    fun `main with match on Option from read_line under nested perform is accepted`() {
        val source = """
            use std::effects::log::{println, Console}
            use std::effects::stdin::{SystemStdin, read_line}

            let main = {} -> perform Console in perform SystemStdin in do
                match read_line {} is
                    Some { val = name } -> println { msg = "hi" }
                    None -> println { msg = "(no input)" }
        """.trimIndent()

        // Print both views: what the typechecker context says vs what the decl carries.
        val parser = MezzeParser()
        val parsedModule = parser.parseParsedModule(source, "test.mz")
        val typeChecker = TypeChecker()
        val tcRes = typeChecker.typeCheck(parsedModule, Paths.get("."))
        val contextType = tcRes.getVariableType("main")
        println("== getVariableType(\"main\"): $contextType")

        val checkRes = typeChecker.checkParsedModule(parsedModule, Paths.get("."), currentModulePath = null)
        val success = checkRes as? TypeChecker.TypeCheckResult.Success
            ?: error("typecheck failed: ${(checkRes as TypeChecker.TypeCheckResult.Failure).errors.joinToString { it.message }}")
        val mainDecl = success.typedModule!!.decls
            .filterIsInstance<TypedLetDecl>()
            .first { it.name == "main" }
        println("== mainDecl.scheme.type:    ${mainDecl.scheme.type}")

        val result = EntryPointRule.check(mainDecl)
        assertEquals(EntryPointRule.Result.Ok, result,
            "expected Ok, got: ${EntryPointRule.errorMessage(result, "main")}")
    }

    @Test
    fun `main that performs an unhandled well-known effect is rejected`() {
        // Console imported but never performed → Log rides main's arrow unhandled.
        // The typechecker types this fine; EntryPointCheck (the CLI rule) rejects it.
        val source = """
            use std::effects::log::{println, Console}

            let main = {} -> println { msg = "hi" }
        """.trimIndent()

        val result = checkMain(source)
        assertTrue(result is EntryPointRule.Result.UnhandledEffects,
            "expected UnhandledEffects (Log leaks at the entry), got: $result")
        val msg = EntryPointRule.errorMessage(result, "main")
        assertNotNull(msg)
        assertTrue(msg!!.contains("perform"),
            "message must tell the user to add a handler, got: $msg")
    }

    /**
     * The manifest names an entry no module defines.
     *
     * `mez build` and the wire runner rejected this; `mez check` SKIPPED its whole
     * entry block when the decl was absent, so the one command whose job is to
     * tell you in advance stayed quiet and the failure surfaced at build. All
     * three now ask [EntryPointCheck.entryError], which owns both halves of the
     * rule — is there an entry, and is it acceptable.
     */
    @Test
    fun `a missing entry is an error, not a skipped check`() {
        val decls = typedDecls("let other = {} -> {}")
        val msg = EntryPointCheck.entryError(decls, "main", emptyMap())
        assertNotNull(msg, "an app whose declared entry is absent must be rejected")
        assertTrue(msg!!.contains("main"), "the message must name the missing entry, got: $msg")
    }

    @Test
    fun `entryError is null when the entry is present and acceptable`() {
        assertNull(EntryPointCheck.entryError(typedDecls("let main = {} -> {}"), "main", emptyMap()))
    }

    @Test
    fun `entryError reports an unhandled effect on the entry it found`() {
        val source = """
            use std::effects::log::{println, Console}

            let main = {} -> println { msg = "hi" }
        """.trimIndent()
        val msg = EntryPointCheck.entryError(typedDecls(source), "main", emptyMap())
        assertNotNull(msg)
        assertTrue(msg!!.contains("perform"), "must tell the user to add a handler, got: $msg")
    }

    /**
     * Which performer to reach for is the effect AUTHOR's to say, written on the
     * effect as `#{ unhandled: "…" }` — for the stdlib's `Log`, `Console`. It
     * used to be a list kept in this file, naming three stdlib effects and none
     * of anyone else's.
     */
    @Test
    fun `an unhandled effect carries its author's advice`() {
        val source = """
            use std::effects::log::{println, Console}

            #{ unhandled: "Answer it with `perform Oracle42 in …`." }
            effect Oracle where { ask: {} -> Int <Oracle> }

            let main = {} -> do
              println { msg = "hi" }
              println { msg = Oracle.ask {}.to_str {} }
        """.trimIndent()
        val parsed = MezzeParser().parseParsedModule(source, "test.mz")
        val wrapped = TypeChecker().typeCheck(parsed, Paths.get("."), enablePrelude = true)
        val decls = wrapped.typedModule!!.decls.filterIsInstance<TypedLetDecl>()

        val msg = EntryPointCheck.entryError(decls, "main", wrapped.metadataByHash)!!

        assertTrue(msg.contains("Oracle: Answer it with `perform Oracle42 in …`."), "this module's effect: $msg")
        assertTrue(msg.contains("Log: Wrap it in `perform Console in …`"), "the stdlib's effect: $msg")
    }

    /**
     * An effect the user never wrote: `CoopAsync` performs `Time` for its deadlines,
     * so an entry under `perform Console, CoopAsync` leaks `Time`. Before this the
     * message said only "performs Time" — nothing about where Time came from, and
     * no advice, because the module never imported `Time` so its metadata was not
     * in reach by hash. Now it names the performer that brought it and finds the
     * advice by name.
     */
    @Test
    fun `an effect brought by an installed performer is traced to it`() {
        val source = """
            use std::effects::async::{ Async, CoopAsync, await }
            use std::effects::log::{ Console, println }
            use std::result

            let main = {} -> perform Console, CoopAsync in do
              let p = Async.spawn { f = {} -> 41 }
              let n = result::get_or { result = await { p = p }, def = 0 } + 1
              println { msg = n.to_str {} }
        """.trimIndent()
        val parsed = MezzeParser().parseParsedModule(source, "test.mz")
        val wrapped = TypeChecker().typeCheck(parsed, Paths.get("."), enablePrelude = true)
        val decls = wrapped.typedModule!!.decls.filterIsInstance<TypedLetDecl>()

        val msg = EntryPointCheck.entryError(decls, "main", wrapped.metadataByHash, wrapped.allEffects, wrapped.performerEffects)!!

        assertTrue(msg.contains("leaves Time unhandled"), "the leaking effect: $msg")
        assertTrue(msg.contains("Time: brought by `CoopAsync`"), "who brought it: $msg")
        // Not yet: the `Time` decl's own advice is two hops away (a module only the
        // performer's module imports) and is not in `allEffects` — tracked as a follow-up.
    }

    /**
     * The `Memory*` file performers implement their effects by performing
     * `MemoryDisk`, so one installed with no `perform MemoryDisk` around it is
     * refused, and the message names `MemoryDisk` and the performer that brought it.
     */
    @Test
    fun `a memory file performer without a MemoryDisk is refused, naming MemoryDisk`() {
        fun entryError(body: String): String? {
            val source = """
                use std::effects::filesystem::{ MemoryDisk, MemoryFileSystem, write_text }
                use std::effects::log::{ Console, println }

                let main = {} -> perform Console in $body
            """.trimIndent()
            val parsed = MezzeParser().parseParsedModule(source, "test.mz")
            val wrapped = TypeChecker().typeCheck(parsed, Paths.get("."), enablePrelude = true)
            val decls = wrapped.typedModule!!.decls.filterIsInstance<TypedLetDecl>()
            return EntryPointCheck.entryError(decls, "main", wrapped.metadataByHash, wrapped.allEffects, wrapped.performerEffects)
        }
        val write = "do\n  write_text { path = \"/f\", text = \"x\" }\n  println { msg = \"done\" }"

        val msg = entryError("perform MemoryFileSystem in $write")
        assertNotNull(msg, "a MemoryFileSystem with no MemoryDisk must be refused")
        assertTrue(msg!!.contains("leaves MemoryDisk unhandled"), "names the missing effect: $msg")
        val brought = msg.substringAfter("MemoryDisk: brought by ", "")
        assertTrue(brought.contains("`MemoryFileSystem`"), "names who brought it: $msg")

        assertNull(entryError("perform MemoryDisk in perform MemoryFileSystem in $write"),
            "under a MemoryDisk the same entry is accepted")
    }

    /**
     * Each entry error carries a CODE, so `mez check --json`, `--explain` and a
     * spec suite can name it. They used to print `Error: …` with no code at all,
     * and `--json` stamped every one of them V0501, the shape errors included.
     */
    @Test
    fun `entry errors carry their codes`() {
        fun code(src: String) = EntryPointCheck.entryDiagnostic(typedDecls(src), "main", emptyMap())?.code
        assertEquals(ErrorCode.V0512_ENTRY_SIGNATURE, code("let other = {} -> {}"), "missing entry")
        assertEquals(ErrorCode.V0512_ENTRY_SIGNATURE, code("let main = {} -> 5"), "returns Int")
        assertEquals(ErrorCode.V0512_ENTRY_SIGNATURE, code("let main = { n } -> {}"), "takes a parameter")
        assertEquals(
            ErrorCode.V0514_ENTRY_EFFECT_UNHANDLED,
            code("use std::effects::log::{println, Console}\n\nlet main = {} -> println { msg = \"hi\" }"),
            "unhandled effect",
        )
        assertNull(code("let main = {} -> {}"), "an acceptable entry has no diagnostic")
    }

    @Test
    fun `an entry diagnostic renders like every other coded error`() {
        val d = EntryPointCheck.entryDiagnostic(typedDecls("let main = {} -> 5"), "main", emptyMap())!!
        assertTrue(d.render().startsWith("error[V0512]: Entry 'main' must return"), d.render())
    }

    @Test
    fun `a pure main is accepted`() {
        assertEquals(EntryPointRule.Result.Ok, checkMain("let main = {} -> {}"))
    }

    @Test
    fun `main that performs an unhandled USER effect is rejected`() {
        // Well-typed (`main : {} -> {} <Oracle, *>`), but Oracle has no handler at
        // the entry. Returns `{}` so it reaches the effect gate, not the return-shape one.
        val source = """
            effect Oracle where { ask: {} -> Int <Oracle> }

            let main = {} -> do
                let n = Oracle.ask {}
                {}
        """.trimIndent()

        val result = checkMain(source)
        assertTrue(result is EntryPointRule.Result.UnhandledEffects,
            "expected UnhandledEffects (Oracle leaks at the entry), got: $result")
        assertTrue((result as EntryPointRule.Result.UnhandledEffects).effects.any { it.first == "Oracle" },
            "message should name Oracle, got: ${result.effects}")
    }
}
