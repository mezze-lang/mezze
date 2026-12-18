package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Diagnostics of programs that check, each changed in one place the way a person or an agent gets it wrong — a typo, a
 * value of another type, a function where a value goes (agent Q's mutation sweep, 2026-12-17). Each is reported once, at
 * the place to change, in the program's own terms.
 */
class MutatedProgramDiagnosticsTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun result(code: String): TypeChecker.TypeCheckResult =
        TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))

    private fun errors(code: String): List<TypeChecker.TypeCheckError> {
        val errors = (result(code) as? TypeChecker.TypeCheckResult.Failure)?.errors.orEmpty()
        assertNull(errors.firstOrNull { it.code.name.startsWith("I0") }?.message, "inference checks the module")
        return errors
    }

    /** [code] is rejected with exactly one diagnostic, shown as `CODE @line:col-line:col message`. */
    private fun once(code: String): String {
        val errors = errors(code)
        assertEquals(1, errors.size, "one diagnostic: ${errors.map { "${it.code} @${it.loc?.startLine}:${it.loc?.startCol} ${it.message}" }}")
        val e = errors.single()
        return "${e.code.name.substringBefore('_')} @${e.loc?.startLine}:${e.loc?.startCol}-${e.loc?.endLine}:${e.loc?.endCol} ${e.message}"
    }

    // ---- an operator with no impl, whose result a method is then called on ----
    // Was T0206 "Cannot resolve inherent method 'to_str': the receiver's type could not be determined", alone: the operator's
    // fault was found, then dropped for the method's that followed from it.

    @Test
    fun `an operator with no impl is reported, not the method called on its result`() = assertEquals(
        "V0402 @1:14-1:16 Cannot use '+' on Int and Str: `Int + …` takes Float, Int or Nat on the right, and the right side is Str.",
        once("""let y = (4 + "1").to_str {}"""),
    )

    @Test
    fun `a function whose operator has no impl at the call, its result's method called`() = assertEquals(
        // The headline is the operator's. Text the body writes on the right of `+` is the body's fault whatever is passed:
        // reported at it, the call labelled with what it passes (was at the call's `4`).
        "V0402 @1:24-1:26 Cannot use '+' on Int and Str",
        once(
            """
            let inc = { x } -> x + "1"
            let y = inc { x = 4 }.to_str {}
            """,
        ),
    )

    // ---- an operator reached through a function given some of its arguments, or passed as a value ----
    // Was "Int, Str does not implement 'NumAdd'. To enable this, implement: impl NumAdd Str for Int having 'out = ...".

    @Test
    fun `an operator of a function given some of its arguments is worded as the operator`() {
        val said = once(
            """
            let add = { x, y } -> x + y
            let add_five = add { x = 5 }
            let r = add_five { y = "10" }
            """,
        )
        assertTrue(said.startsWith("V0402 @3:9-3:29 Cannot use '+' on Int and Str: `add_five` is `add` given some of its arguments, and `add` uses `+` (line 1, col 23), and here its left side is Int."), said)
    }

    @Test
    fun `an operator of a function passed as a value is worded as the operator`() {
        val said = once(
            """
            let add = { x, y } -> x + y
            let twice = { f, x } -> f { x = x, y = "1" }
            let r = twice { f = add, x = 5 }
            """,
        )
        assertTrue(said.startsWith("V0402 @3:21-3:23 Cannot use '+' on Int and Str: `add` uses `+` (line 1, col 23), and here its left side is Int."), said)
    }

    @Test
    fun `a function given where an operator takes a value is said to be one, at the argument`() {
        val said = once(
            """
            let double = { x } -> x * 2
            let r = double { x = { y } -> y }
            """,
        )
        assertTrue(said.startsWith("V0402 @2:22-2:31 Cannot use '*' on a function: `double` uses `*` on `x` (line 1, col 23), and here `x` is a function, one called as `f { y = … }`."), said)
    }

    // ---- an extra field passed to a function whose record is open, given only some of its fields ----
    // Was an internal failure: "Key extra is missing in the map".

    @Test
    fun `a partial application passing a field an open record takes is checked`() {
        val r = result(
            """
            let process : { x: Int, y: Int, ... } -> Int = { x, y } -> x + y
            let p = process { x = 5, extra = 1 }
            """,
        )
        assertTrue(r is TypeChecker.TypeCheckResult.Success, "checks: ${(r as? TypeChecker.TypeCheckResult.Failure)?.errors?.map { it.message }}")
    }

    // ---- performers ----

    @Test
    fun `a misspelled performer is reported at its name, with the one meant`() = assertEquals(
        "V0702 @3:26-3:31 Unknown performer 'Consle' — did you mean 'Console'?",
        once(
            """
            use std::effects::log::{ Console, println }

            let main = {} -> perform Consle in println { msg = "hi" }
            """,
        ),
    )

    @Test
    fun `a module not found is the one fault, not each name its use brings`() {
        val said = once(
            """
            use std::effects::loog::{ Console, println }

            let main = {} -> perform Console in println { msg = "hi" }
            """,
        )
        assertTrue(said.startsWith("M0801 @1:19-1:22 Module not found: std::effects::loog"), said)
    }

    // ---- patterns ----

    @Test
    fun `a constructor pattern leaving out its field says how to write it, at the pattern`() = assertEquals(
        "V0602 @4:7-4:8 Non-exhaustive record pattern: missing field `val`. Name it (`{ val }`), or write `{ ... }` to ignore the fields left out.",
        once(
            """
            type Opt = | Has { val: Int }, Empty |

            let get = { o: Opt } -> match o is
              Has {} -> 1
              Empty -> 0
            """,
        ),
    )

    // ---- a method whose receiver's type is settled only after the call is typed ----
    // Was "No 'filter' for the receiver's type", placed over the whole declaration.

    @Test
    fun `a method the receiver's settled type lacks is reported at the call, with what the type is`() {
        val e = errors(
            """
            type Event = | Added { n: Int }, Removed { n: Int } |

            let apply = { items, event } -> match event is
              Added { n } -> items.append { val = n }
              Removed { n } -> items.filter { f = { x } -> x != n }
            """,
        ).single()
        assertEquals("5:20-5:55", "${e.loc?.startLine}:${e.loc?.startCol}-${e.loc?.endLine}:${e.loc?.endCol}")
        assertTrue(e.message.startsWith("this record has no method `filter`"), e.message)
        assertTrue(e.hints.any { it.startsWith("nothing says what `items` is") }, "${e.hints}")
    }

    // ---- records ----

    @Test
    fun `a field a function reads, spelled one letter off one the record has, names it`() {
        val e = errors(
            """
            let name_of = { user } -> user.namme
            let n = name_of { user = { name = "ana" } }
            """,
        ).first()
        assertEquals("`user` has no field `namme`, but it has `name`, spelled nearly so", e.message)
        assertTrue(e.hints.any { "one spelling is a typo" in it }, "${e.hints}")
    }

    @Test
    fun `a Seq given where a List is taken says the two differ`() {
        val e = errors(
            """
            let f = { xs: List Int } -> xs
            let g = f { xs = [1] }
            """,
        ).single()
        assertEquals("`xs` must be List Int, but this is [Int]", e.message)
        assertTrue(e.hints.any { "`[...]` builds a Seq" in it }, "${e.hints}")
    }
}
