package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.module.ModuleTypeChecker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * `as` renames an import (the keyword table: "`as` | rename an import"), and an effect, a performer and an ability
 * are imports like any other: `use std::effects::log::{ Log as Logger }` is `Log` under the name `Logger` — in an
 * operation call, in an effect row, as the effect of an `impl`, and `{ Console as Out }` as the handler of a
 * `perform`. The alias is a local name only: identity is the declaration's, so two modules that call one effect
 * different things interoperate, and a row says `<Log>` whatever it was spelled.
 *
 * Before: `Logger.log { … }` was V0505 "Effect 'Logger' is not defined", `<Logger>` was an effect no body performs,
 * `perform Out in …` was "Unknown performer 'Out'", and a performer written `impl Journal for Quiet` in one module
 * crashed the checker of any module that imported it ("Effect 'Journal' not found in declarations or imports").
 * A whole-module import was worse: `l::Log.log { … }` under `use std::effects::log as l` typed as `{} -> 'a`,
 * performing nothing, so a pure annotation over it was accepted.
 */
class EffectImportRenameTest {

    @TempDir lateinit var dir: Path

    @BeforeEach fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
    }

    private fun write(name: String, body: String) {
        val src = Files.createDirectories(dir.resolve("src"))
        Files.writeString(src.resolve("$name.mz"), body.trimIndent())
    }

    private fun check(app: String): TypeChecker.TypeCheckResult {
        write("app", app)
        return TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app.trimIndent(), "app.mz"), dir.resolve("src"), enablePrelude = true)
    }

    private fun errors(r: TypeChecker.TypeCheckResult) = (r as? TypeChecker.TypeCheckResult.Failure)?.errors.orEmpty().map { "${it.code}: ${it.message}" }

    /** Checks with no error and no warning: an alias used is not an unused import. */
    private fun clean(app: String) {
        val r = check(app)
        assertTrue(r is TypeChecker.TypeCheckResult.Success, "expected it to check: ${errors(r)}")
        val warnings = (r as TypeChecker.TypeCheckResult.Success).warnings.map { it.message }
        assertTrue(warnings.isEmpty(), "no warnings: $warnings")
    }

    // ── the stdlib's effects, renamed ──────────────────────────────────────────

    @Test
    fun `a renamed effect's operation is called through the alias and annotated with it`() = clean("""
        use std::effects::log::{ Log as Logger }

        pub let shout : { msg: Str } -> {} <Logger> = { msg } -> Logger.log { level = Info, msg }
    """)

    @Test
    fun `a row written with the alias is the row the effect's functions perform`() = clean("""
        use std::effects::log::{ Log as Logger, info }

        pub let note : {} -> {} <Logger> = {} -> info { msg = "x" }
    """)

    @Test
    fun `an operation called through the alias still performs the effect`() {
        val e = errors(check("""
            use std::effects::log::{ Log as Logger }

            pub let pure : {} -> {} = {} -> Logger.log { level = Info, msg = "x" }
        """))
        assertEquals(1, e.size, "$e")
        assertTrue(e.single().contains("Log") && !e.single().contains("V0505"), "the effect is performed, not unknown: $e")
    }

    @Test
    fun `a lowercase alias is the effect as well`() = clean("""
        use std::effects::log::{ Log as logger }

        pub let shout : {} -> {} <logger> = {} -> logger.log { level = Info, msg = "x" }
    """)

    @Test
    fun `a renamed performer handles its effect`() = clean("""
        use std::effects::log::{ Console as Out, println }

        pub let main = {} -> perform Out in println { msg = "hi" }
    """)

    @Test
    fun `a renamed effect with an associated type and its renamed performer keep the type`() {
        val risky = """
            use std::effects::exception::{ Exception as Failure, ExceptionToResult as ToResult }

            let risky : { n: Int } -> Int <Failure having 'error = Str> = { n } ->
              if n > 3 then Failure.throw { error = "big" } else n
        """.trimIndent()
        clean("$risky\n\npub let safe : { n: Int } -> Result Int Str <*> = { n } -> perform ToResult in Ok { val = risky { n } }")
        // The performer's result shape is found under its alias: a body that is no Result is refused, as it is
        // under `ExceptionToResult` — before, the alias had no shape and it was accepted, then crashed at run time.
        val e = errors(check("$risky\n\npub let wrong = { n: Int } -> perform ToResult in risky { n }"))
        assertTrue(e.any { it.startsWith("T0201") && it.contains("Result") }, "$e")
    }

    @Test
    fun `a renamed ability is a constraint and a receiverless operation`() = clean("""
        use std::abilities::compare::{ Eq as Same }

        pub let same : { a: 'a, b: 'a } with Same 'a -> Bool = { a, b } -> Same.eq { it = a, r = b }
    """)

    @Test
    fun `an effect reached through a module alias is called and written qualified`() = clean("""
        use std::effects::log as l

        pub let shout : {} -> {} <l::Log> = {} -> l::Log.log { level = Info, msg = "x" }
        pub let note : {} -> {} <l::Log> = {} -> l::info { msg = "x" }
    """)

    @Test
    fun `an operation called through a module alias performs its effect`() {
        val e = errors(check("""
            use std::effects::log as l

            pub let pure : {} -> {} = {} -> l::Log.log { level = Info, msg = "x" }
        """))
        assertEquals(1, e.size, "a pure annotation over an effect operation is refused: $e")
        assertTrue(e.single().contains("Log"), "$e")
    }

    @Test
    fun `an alias whose declared name is another effect here is refused where it is used`() {
        val e = check("""
            use std::effects::log::{ Log as StdLog }

            effect Log where { log: { msg: Str } -> {} <Log> }

            pub let f = {} -> StdLog.log { level = Info, msg = "x" }
        """)
        val err = (e as TypeChecker.TypeCheckResult.Failure).errors.single()
        assertEquals(ErrorCode.V0701_DUPLICATE_DECLARATION, err.code, err.message)
        assertEquals(
            "'StdLog' is the effect declared as 'Log', and 'Log' in this module is a different effect. " +
                "Effects are told apart in an effect row by their declared names, so one module cannot use two different effects both declared 'Log'.",
            err.message,
        )
        assertEquals(5, err.loc?.startLine)
    }

    // ── across the project's modules ──────────────────────────────────────────

    @Test
    fun `two modules calling one effect different names interoperate`() {
        write("shop", """
            use std::effects::log::{ Log as Journal }

            pub let audit : { msg: Str } -> {} <Journal> = { msg } -> Journal.log { level = Info, msg }
        """)
        clean("""
            use std::effects::log::{ Log as Logger }
            use shop::{ audit }

            pub let both : {} -> {} <Logger> = {} -> do
              audit { msg = "one" }
              Logger.log { level = Info, msg = "two" }
        """)
    }

    @Test
    fun `a performer written against a renamed effect handles it in the module that imports it`() {
        write("quiet", """
            use std::effects::log::{ Log as Journal, LogLevel }

            impl Journal for Quiet where {
              log = { level, msg } -> {}
            }
        """)
        clean("""
            use std::effects::log::{ println }
            use quiet::{ Quiet }

            pub let main = {} -> perform Quiet in println { msg = "hidden" }
        """)
    }

    @Test
    fun `a project effect renamed by its importer, with its performer renamed too`() {
        write("audit", """
            effect Audit where { record: { msg: Str } -> {} <Audit> }

            impl Audit for Drop where { record = { msg } -> {} }
        """)
        clean("""
            use audit::{ Audit as Trail, Drop as Ignore }

            let track : {} -> {} <Trail> = {} -> Trail.record { msg = "x" }

            pub let main = {} -> perform Ignore in track {}
        """)
    }
}
