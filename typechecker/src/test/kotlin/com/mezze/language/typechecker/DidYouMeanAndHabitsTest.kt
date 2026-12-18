package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a misspelt or foreign name is told: only names of its own kind that are close to it (`totl` → `total`,
 * never `Some`), the `use` line when what it meant is not imported, and the Mezze way for what other languages
 * write (`nil`, `self`, `String`, `{ b: bool }`). One mistake gives one diagnostic: a name used twice, a misspelt
 * impl operation, an impl of a misspelt ability, a name imported from a module that failed.
 */
class DidYouMeanAndHabitsTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() { TypeChecker.clearCache(); ModuleResolver.clearCache() }
    @AfterEach fun tearDown() { TypeChecker.clearCache(); ModuleResolver.clearCache() }

    private fun check(src: String, strict: Boolean = false, at: Path = dir, file: String = "app.mz"): TypeChecker.TypeCheckResult =
        TypeChecker(strictTopLevel = strict).checkParsedModule(MezzeParser().parseParsedModule(src.trimIndent() + "\n", file), at, enablePrelude = true)

    private fun errorsOf(src: String, strict: Boolean = false): List<TypeChecker.TypeCheckError> =
        (check(src, strict) as? TypeChecker.TypeCheckResult.Failure)?.errors ?: emptyList()

    private fun warningsOf(src: String): List<TypeChecker.TypeCheckWarning> = when (val r = check(src)) {
        is TypeChecker.TypeCheckResult.Failure -> r.warnings
        is TypeChecker.TypeCheckResult.Success -> r.warnings
    }

    private fun only(code: ErrorCode, errors: List<TypeChecker.TypeCheckError>): TypeChecker.TypeCheckError {
        assertEquals(1, errors.size, "one error, got: ${errors.map { "${it.code}: ${it.message}" }}")
        return errors.single().also { assertEquals(code, it.code, it.message) }
    }

    // ── values ─────────────────────────────────────────────────────────────

    @Test
    fun `a misspelt value is offered only the close value, not constructors`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let total = 3\nlet y = totl + 1"))
        assertEquals("Undefined variable or function: totl. Did you mean: total", e.message)
        val fix = e.fixHints.single() as FixHint.Suggestion
        assertEquals(listOf("total"), fix.edits.map { it.newText })
        assertEquals("2:9-2:12", fix.loc.let { "${it.startLine}:${it.startCol}-${it.endLine}:${it.endCol}" })
    }

    @Test
    fun `a misspelt imported function is offered it, and its import is not called unused`() {
        val r = check(
            """
            use std::effects::log::{ Console, println }
            let main = {} -> perform Console in do
              prnt { msg = "x" }
            """,
        ) as TypeChecker.TypeCheckResult.Failure
        assertEquals("Undefined variable or function: prnt. Did you mean: println", only(ErrorCode.V0702_UNDEFINED_VARIABLE, r.errors).message)
        assertFalse(r.warnings.any { it.code == WarningCode.W0102_UNUSED_IMPORT }, "println is the fix, not unused: ${r.warnings.map { it.message }}")
    }

    @Test
    fun `a misspelling of a function nothing imports names it and its use line`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let f = {} -> prnt { msg = \"x\" }"))
        assertTrue(e.message.contains("Did you mean `print`? It is exported from std::effects::log — try `use std::effects::log::{ print }`"), e.message)
        val fix = e.fixHints.filterIsInstance<FixHint.Suggestion>().single()
        assertEquals(listOf("print", "use std::effects::log::{ print }\n"), fix.edits.map { it.newText })
        assertEquals(FixHint.Placement.BEFORE, fix.edits[1].at)
    }

    @Test
    fun `a short name is not answered with a stdlib name one letter off`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let f = {} -> zq + 1"))
        assertEquals("Undefined variable or function: zq", e.message)
    }

    @Test
    fun `null and its relatives get the Option note, not a guess`() {
        for (name in listOf("nil", "null", "undefined")) {
            val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let f = {} -> $name"))
            assertEquals("Undefined variable or function: $name", e.message)
            assertEquals(
                listOf("Mezze has no `$name`: a value that may be missing is an `Option` — write `None`, or `Some { val = x }` when there is one"),
                e.hints,
            )
            assertTrue(e.fixHints.none { it is FixHint.Rename }, e.fixHints.toString())
        }
    }

    @Test
    fun `self is told to use the parameter, once for every use`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("type Point = { x: Int, y: Int }\nlet norm = { p: Point } -> self.x * self.x"))
        assertEquals("Undefined variable or function: self", e.message)
        assertEquals(
            listOf(
                "Mezze has no `self`: a function receives the value it works on as a named parameter, and the body uses that name — here, `p`",
                "`self` is used 2 times (line 2); the same fix covers every use",
            ),
            e.hints,
        )
    }

    @Test
    fun `a name missing on several lines is one error that lists the others`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let a = {} -> missing_thing + 1\nlet b = {} -> missing_thing + 2"))
        assertEquals(1, e.loc!!.startLine)
        assertEquals(listOf(2), e.related.map { it.startLine })
    }

    @Test
    fun `a pattern that leaves out the field the arm uses says so`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let f = { v } -> match v is\n  X {} -> val\n  _ -> 0"))
        assertEquals(listOf("`X {}` does not bind `val`; write `X { val } -> …`"), e.hints)
    }

    // ── types ──────────────────────────────────────────────────────────────

    @Test
    fun `another language's type names get Mezze's`() {
        val str = only(ErrorCode.T0213_UNKNOWN_TYPE, errorsOf("let f = { s: String } -> s"))
        assertEquals("unknown type: 'String' — no declaration, import, or builtin defines it. Did you mean 'Str'?", str.message)
        assertEquals(listOf("Mezze's name for this type is `Str`"), str.hints)
        val int = only(ErrorCode.T0213_UNKNOWN_TYPE, errorsOf("let f = { x: Integer } -> x"))
        assertEquals("unknown type: 'Integer' — no declaration, import, or builtin defines it. Did you mean 'Int'?", int.message)
    }

    @Test
    fun `a misspelt type is offered the close one only`() {
        val e = only(ErrorCode.T0213_UNKNOWN_TYPE, errorsOf("type Point = { x: Int, y: Int }\nlet f = { p: Pont } -> p.x"))
        assertEquals("unknown type: 'Pont' — no declaration, import, or builtin defines it. Did you mean 'Point'?", e.message)
    }

    @Test
    fun `an unknown type nothing is close to lists nothing`() {
        val e = only(ErrorCode.T0213_UNKNOWN_TYPE, errorsOf("let f = { p: Qwxz } -> p"))
        assertEquals("unknown type: 'Qwxz' — no declaration, import, or builtin defines it", e.message)
    }

    @Test
    fun `a lowercase primitive name in a type is warned as the type variable it is`() {
        val w = warningsOf("let f = { b: bool } -> b").filter { it.code == WarningCode.W0702_LOWERCASE_TYPE_NAME }
        assertEquals(listOf("`bool` here is a type variable, so it accepts any type — did you mean `Bool`?"), w.map { it.message })
        assertEquals("1:14-1:17", w.single().loc!!.let { "${it.startLine}:${it.startCol}-${it.endLine}:${it.endCol}" })
        assertTrue(warningsOf("let f = { s: string } -> s").any { it.code == WarningCode.W0702_LOWERCASE_TYPE_NAME && it.message.contains("`Str`") })
        assertTrue(warningsOf("let f = { b: 'a } -> b").none { it.code == WarningCode.W0702_LOWERCASE_TYPE_NAME })
    }

    // ── tags ───────────────────────────────────────────────────────────────

    @Test
    fun `a tag one typo from a declared constructor is warned`() {
        val w = warningsOf("type C = | Red, Green |\nlet c = Gren").filter { it.code == WarningCode.W0701_LIKELY_MISSPELLED_TAG }
        assertEquals(1, w.size, w.toString())
        assertTrue(w.single().message.startsWith("`Gren` is not a declared constructor — did you mean `Green`"), w.single().message)
    }

    @Test
    fun `a misspelt arm of an inferred match is warned against the tag written elsewhere`() {
        val w = warningsOf("let t = { c } -> match c is\n  Red -> 1\n  Greeen -> 2\n  _ -> 3\nlet a = t { c = Green }\nlet b = t { c = Green }")
            .filter { it.code == WarningCode.W0701_LIKELY_MISSPELLED_TAG }
        assertEquals(listOf("Greeen"), w.map { it.message.substringAfter('`').substringBefore('`') })
    }

    @Test
    fun `an arm for a tag never made, beside a tag made and never matched, is warned`() {
        val w = warningsOf("let p = { color } -> match color is\n  Reds -> 1\n  _ -> 0\nlet r = p { color = Red }")
            .filter { it.code == WarningCode.W0701_LIKELY_MISSPELLED_TAG }
        assertEquals(listOf("Reds"), w.map { it.message.substringAfter('`').substringBefore('`') })
    }

    @Test
    fun `tags meant as new are not warned`() {
        assertTrue(warningsOf("let a = { x } -> match x is\n  Add -> 1\n  Sub -> 2\n  Mul -> 3\nlet r = a { x = Add }")
            .none { it.code == WarningCode.W0701_LIKELY_MISSPELLED_TAG })
    }

    @Test
    fun `a misspelt arm of a declared group is the one error, not also a warning`() {
        val r = check("type S = | Shipped { days: Int }, Queued |\nlet f = { s: S } -> match s is\n  Shiped { days } -> days\n  Queued -> 0")
            as TypeChecker.TypeCheckResult.Failure
        assertEquals(listOf(ErrorCode.V0704_UNKNOWN_CONSTRUCTOR), r.errors.map { it.code })
        assertTrue(r.warnings.none { it.code == WarningCode.W0701_LIKELY_MISSPELLED_TAG }, r.warnings.toString())
    }

    // ── performers ─────────────────────────────────────────────────────────

    @Test
    fun `a performer not imported gets the use line, extending the module's existing use`() {
        val console = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("use std::effects::log::{ println }\n\nlet main = {} -> perform Console in println { msg = \"x\" }"))
        assertEquals("Unknown performer 'Console': it is not imported here — std::effects::log exports it", console.message)
        assertEquals(listOf("add the import: `use std::effects::log::{ Console, println }`"), console.hints)
        // The fix rewrites the module's `use` of std::effects::log with `Console` added.
        val edit = (console.fixHints.single() as FixHint.Suggestion).edits.single()
        assertEquals("use std::effects::log::{ Console, println }", edit.newText)
        assertEquals(FixHint.Placement.REPLACE, edit.at)
        assertEquals(1, edit.loc.startLine)
        val exc = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("use std::effects::exception::{ throw }\n\nlet f = {} -> perform ExceptionToResult in throw { error = \"x\" }"))
        assertEquals("Unknown performer 'ExceptionToResult': it is not imported here — std::effects::exception exports it", exc.message)
        assertEquals(listOf("add the import: `use std::effects::exception::{ ExceptionToResult, throw }`"), exc.hints)
    }

    @Test
    fun `a performer with no import at all gets a new use line`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let f = {} -> perform Console in 1"))
        assertEquals(listOf("add the import: `use std::effects::log::{ Console }`"), e.hints)
    }

    @Test
    fun `a performer nothing exports is still told to declare one`() {
        val e = only(ErrorCode.V0702_UNDEFINED_VARIABLE, errorsOf("let f = {} -> perform Nowhere in 1"))
        assertTrue(e.message.contains("impl SomeEffect for Nowhere"), e.message)
    }

    @Test
    fun `an imported performer that is never installed says the perform is missing, not to remove it`() {
        val w = warningsOf("use std::effects::log::{ Console, println }\n\nlet main = {} -> println { msg = \"x\" }")
            .filter { it.code == WarningCode.W0102_UNUSED_IMPORT }
        assertEquals(
            listOf("'Console' is imported but never installed: `main` performs `Log` and nothing handles it. Run its body under the performer: `perform Console in …`"),
            w.map { it.message },
        )
        assertTrue(w.single().fixHints.isEmpty(), "no removal: ${w.single().fixHints}")
    }

    // ── impls ──────────────────────────────────────────────────────────────

    @Test
    fun `a misspelt effect operation in a performer is one did-you-mean`() {
        val e = only(ErrorCode.V0405_IMPL_EXTRA_METHOD, errorsOf(
            """
            effect Audit where {
              record: { msg: Str } -> {}
            }
            impl Audit for Quiet where {
              recrod = { msg } -> {}
            }
            """,
        ))
        assertEquals("Effect 'Audit' has no operation 'recrod' — did you mean 'record'?", e.message)
        assertEquals(listOf("record"), (e.fixHints.single() as FixHint.Suggestion).edits.map { it.newText })
    }

    @Test
    fun `a missing effect operation is shown with its parameters`() {
        val e = only(ErrorCode.V0404_IMPL_MISSING_METHOD, errorsOf(
            """
            effect Audit where {
              record: { msg: Str, level: Int } -> {},
              flush: {} -> {}
            }
            impl Audit for Quiet where {
              flush = {} -> {}
            }
            """,
        ))
        assertTrue(e.message.endsWith("Add: record = { msg, level } -> …"), e.message)
    }

    @Test
    fun `a misspelt ability method in an impl is one did-you-mean`() {
        val errors = errorsOf(
            """
            ability Summary for 'a where {
              summarize: { it: 'a } -> Str
            }
            type Post = { user: Str }
            impl Summary for Post where { sumarize = { it } -> it.user }
            """,
        )
        val e = only(ErrorCode.V0405_IMPL_EXTRA_METHOD, errors)
        assertEquals("Ability 'Summary' has no method 'sumarize' — did you mean 'summarize'?", e.message)
    }

    @Test
    fun `an impl of a misspelt ability names it, and its calls are not failed again`() {
        val e = only(ErrorCode.V0505_EFFECT_NOT_DEFINED, errorsOf(
            """
            ability Summary for 'a where {
              summarize: { it: 'a } -> Str
            }
            type Post = { user: Str }
            impl Sumary for Post where { summarize = { it } -> it.user }
            let s = { p: Post } -> p.summarize {}
            """,
        ))
        assertEquals("There is no ability or effect named 'Sumary' — did you mean the ability 'Summary'?", e.message)
        assertEquals("5:6", "${e.loc!!.startLine}:${e.loc!!.startCol}")
    }

    @Test
    fun `an impl of an ability nothing declares, for a declared type, is not called an effect`() {
        val e = only(ErrorCode.V0505_EFFECT_NOT_DEFINED, errorsOf("type Post = { user: Str }\nimpl Zzyzx for Post where { go = { it } -> 1 }"))
        assertEquals("There is no ability or effect named 'Zzyzx'", e.message)
    }

    @Test
    fun `an impl for a misspelt type names the type`() {
        val e = only(ErrorCode.V0715_IMPL_TARGET_NOT_A_TYPE, errorsOf(
            """
            ability Summary for 'a where {
              summarize: { it: 'a } -> Str
            }
            type Post = { user: Str }
            impl Summary for Pots where { summarize = { it } -> "x" }
            """,
        ))
        assertEquals("There is no type 'Pots' to implement 'Summary' for — did you mean 'Post'?", e.message)
    }

    // ── matches ────────────────────────────────────────────────────────────

    @Test
    fun `a missing arm is given as a pattern to paste`() {
        val e = only(ErrorCode.V0601_NON_EXHAUSTIVE_MATCH, errorsOf(
            "type S = | Shipped { days: Int }, Queued, Blue |\nlet f = { s: S } -> match s is\n  Queued -> 0",
        ))
        assertEquals(listOf("add the missing arms: `Shipped { ... } -> …`, `Blue -> …`"), e.hints)
    }

    /** [src] with [fix]'s edits made: each span inclusive, its text put in place of it, before it or after it. */
    private fun applied(src: String, fix: FixHint.Suggestion): String {
        val lines = src.trimIndent().plus("\n").split("\n")
        fun offset(line: Int, col: Int) = lines.take(line - 1).sumOf { it.length + 1 } + col - 1
        var text = lines.joinToString("\n")
        for (e in fix.edits.sortedByDescending { offset(it.loc.startLine, it.loc.startCol) }) {
            val start = offset(e.loc.startLine, e.loc.startCol)
            val end = offset(e.loc.endLine, e.loc.endCol) + 1
            text = when (e.at) {
                FixHint.Placement.REPLACE -> text.substring(0, start) + e.newText + text.substring(end)
                FixHint.Placement.BEFORE -> text.substring(0, start) + e.newText + text.substring(start)
                FixHint.Placement.AFTER -> text.substring(0, end) + e.newText + text.substring(end)
            }
        }
        return text
    }

    @Test
    fun `the missing arms are inserted as code that checks`() {
        val src = "type S = | Shipped { days: Int }, Queued, Blue |\nlet f = { s: S } -> match s is\n  Queued -> 0\n\nlet g = 1"
        val e = only(ErrorCode.V0601_NON_EXHAUSTIVE_MATCH, errorsOf(src))
        val fixed = applied(src, e.fixHints.single() as FixHint.Suggestion)
        assertEquals(
            "type S = | Shipped { days: Int }, Queued, Blue |\nlet f = { s: S } -> match s is\n  Queued -> 0\n" +
                "  Shipped { ... } -> crash { msg = \"todo: Shipped\" }\n  Blue -> crash { msg = \"todo: Blue\" }\n\nlet g = 1\n",
            fixed,
        )
        assertEquals(emptyList<String>(), errorsOf(fixed).map { "${it.code}: ${it.message}" })
    }

    @Test
    fun `the missing impl operation is inserted as code that checks`() {
        val src = """
            effect Audit where {
              record: { msg: Str, level: Int } -> {},
              flush: {} -> {}
            }
            impl Audit for Quiet where {
              flush = {} -> {}
            }
            """
        val e = only(ErrorCode.V0404_IMPL_MISSING_METHOD, errorsOf(src))
        val fixed = applied(src, e.fixHints.single() as FixHint.Suggestion)
        assertTrue(fixed.contains("  flush = {} -> {},\n  record = { msg, level } -> crash { msg = \"todo: record\" }\n}"), fixed)
        assertEquals(emptyList<String>(), errorsOf(fixed).map { "${it.code}: ${it.message}" })
    }

    // ── codes of their own ─────────────────────────────────────────────────

    @Test
    fun `a comptime thunk that captures a parameter is found by check`() {
        // As `mez check` checks it: a program, whose validation runs before anything is lowered.
        val src = """
            use std::comptime::{ Comptime, ComptimeEval }
            use std::effects::noop::{ noop }

            let scale = { n: Int } -> perform ComptimeEval in Comptime.comptime { eval = {} -> do
              noop {}
              n * 2
            }
            """
        val errors = try { errorsOf(src, strict = true).map { it.code to it.message } }
            catch (e: com.mezze.language.typechecker.TypeCheckError) { listOf(e.code to (e.message ?: "")) }
        assertEquals(1, errors.size, errors.toString())
        assertEquals(ErrorCode.V0802_COMPTIME_NOT_CLOSED, errors[0].first)
        assertTrue(errors[0].second.startsWith("`comptime` cannot capture `n`"), errors[0].second)
    }

    @Test
    fun `an Eq written without a Hash has its own code`() {
        val errors = errorsOf(
            """
            use std::abilities::compare::{ Eq }
            newtype P = Int
            impl Eq for P where {
              eq = { it, r } -> match it is
                P.(a) -> match r is
                  P.(b) -> a % 10 == b % 10,
              neq = { it, r } -> match it is
                P.(a) -> match r is
                  P.(b) -> a % 10 != b % 10
            }
            """,
        )
        assertTrue(errors.any { it.code == ErrorCode.V0425_EQ_WITHOUT_HASH }, errors.map { "${it.code}: ${it.message}" }.toString())
        assertTrue(errors.none { it.code == ErrorCode.V0401_ABILITY_NOT_DEFINED }, errors.map { it.code }.toString())
    }

    @Test
    fun `a handler whose type does not cover what is thrown has its own code`() {
        val errors = errorsOf(
            """
            use std::effects::exception::{ Exception }

            type Small = | NotFound, Denied |
            impl Exception for OnlyTwo having 'error = Small where {
              throw = { error } -> cont.abort { val = 0 }
            }
            let lookup = { id: Int } -> if id == 0 then Exception.throw { error = NotFound } else Exception.throw { error = Broken }
            let run = {} -> perform OnlyTwo in lookup { id = 1 }
            """,
        )
        assertTrue(errors.any { it.code == ErrorCode.V0515_HANDLER_TYPE_MISMATCH }, errors.map { "${it.code}: ${it.message}" }.toString())
        assertTrue(errors.none { it.code == ErrorCode.V0501_EFFECT_NOT_HANDLED }, errors.map { it.code }.toString())
    }

    @Test
    fun `an ability import a receiverless call needs is not called unnecessary`() {
        // Without the import, `Default.default {}` finds no impl today; with it, it does — so it is not needless.
        assertTrue(warningsOf("use std::abilities::default::{ Default }\nlet n: Int = Default.default {}")
            .none { it.code == WarningCode.W0105_UNNECESSARY_IMPORT })
        assertTrue(warningsOf("use std::abilities::default::{ Default }\nlet n = 1")
            .any { it.code == WarningCode.W0105_UNNECESSARY_IMPORT })
    }

    // ── a line cut off from the one before ─────────────────────────────────

    @Test
    fun `xs bracket 0 says Mezze has no indexing`() {
        val e = only(ErrorCode.V0710_TOP_LEVEL_EXPRESSION, errorsOf("let xs = [1, 2, 3]\nlet y = xs[0]", strict = true))
        assertEquals("`xs[0]` is not indexing: Mezze has no `[ ]` index, so `[0]` is read as a new list, alone at the top level", e.message)
        assertEquals(listOf("get an element with `xs.get { i = 0 }`, which gives an `Option` (`None` when out of range)"), e.hints)
    }

    @Test
    fun `a call's record on the next line says it is not passed`() {
        val e = only(ErrorCode.V0710_TOP_LEVEL_EXPRESSION, errorsOf("let add = { a, b } -> a + b\nlet x = add\n  { a = 1, b = 2 }", strict = true))
        assertTrue(e.message.startsWith("This record is not passed to `add`"), e.message)
    }

    @Test
    fun `several lines after perform without do say do is missing`() {
        val e = errorsOf(
            "use std::effects::log::{ Console, println }\n\nlet main = {} -> perform Console in\n  println { msg = \"a\" }\n  println { msg = \"b\" }",
            strict = true,
        ).single { it.code == ErrorCode.V0710_TOP_LEVEL_EXPRESSION }
        assertEquals("This line is not part of `main`: after `perform Console in`, only one expression belongs to it unless the lines are in a `do` block", e.message)
        assertEquals(listOf("write `perform Console in do` and indent the lines under it"), e.hints)
    }

    // ── a module that failed ───────────────────────────────────────────────

    @Test
    fun `what uses a name missing from a failed module is not failed again`() {
        val root = Files.createDirectories(dir.resolve("proj"))
        Files.writeString(root.resolve("Mezze.toml"), "[package]\nname = \"proj\"\nversion = \"0.1.0\"\n")
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("src/lib.mz"), "pub let twice = { x: Int } -> x * \"2\"\npub let one = 1\n")
        val r = check(
            """
            use std::effects::log::{ Console, println }
            use lib::{ twice, one }

            let calc = { n: Int } -> twice { x = n } + one
            let main = {} -> perform Console in println { msg = "${'$'}(calc { n = 2 }.to_str {})" }
            """,
            at = root.resolve("src"),
        ) as TypeChecker.TypeCheckResult.Failure
        val own = r.errors.filter { it.loc?.file?.endsWith("app.mz") == true }
        assertEquals(listOf(ErrorCode.M0804_MODULE_HAS_ERRORS), own.map { it.code }, own.map { "${it.code}: ${it.message}" }.toString())
    }
}
