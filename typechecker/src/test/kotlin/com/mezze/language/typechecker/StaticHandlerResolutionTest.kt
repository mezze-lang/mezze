package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.HandleIR
import com.mezze.language.truffleir.NodeIR
import com.mezze.language.truffleir.PerformOpIR
import com.mezze.language.truffleir.transformChildren
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * The SHAPE of the IR for `perform H in E.op { … }`: when everything the body can do is
 * statically an operation of H's own effect, no handler install is emitted and the
 * operation is a direct call. Each refusal is pinned too, because every one of them is a
 * case where eliding the install would change what the program does — code the compiler
 * cannot see might perform the effect and find no handler.
 *
 * A value test cannot see any of this: with or without the install the answer is the
 * same, which is the point of the optimisation. `StaticHandlerValuesTest` in the
 * interpreter holds the answers.
 */
class StaticHandlerResolutionTest {

    // Real stdlib handlers, because only stdlib code may call a `__native_…` and an
    // operation qualifies only when its body IS one: `SystemTime`'s three operations
    // are bare native calls, `Console.log` calls a Mezze function for its argument,
    // and `FrozenTime` carries a value.
    private val prelude = """
        use std::effects::time::{ Time, SystemTime, FrozenTime, monotonic, sleep }
        use std::datetime::{ Duration }
        use std::effects::log::{ Log, Console }
        use std::polyglot::core::{ Polyglot, Runtime }
        use std::datetime::{ duration_zero }
        use std::collections::seq
    """.trimIndent()

    private fun lower(body: String): List<FunctionIR> =
        TypeChecker().typeCheck(
            MezzeParser().parseParsedModule(prelude + "\n" + body.trimIndent(), "p.mz"),
            Paths.get("."), true, null,
        ).loweredFunctions

    private fun fn(body: String, name: String): FunctionIR =
        lower(body).single { it.sourceFile == "p.mz" && it.name == name }

    private fun count(node: NodeIR, p: (NodeIR) -> Boolean): Int {
        var n = if (p(node)) 1 else 0
        node.transformChildren { c -> n += count(c, p); c }
        return n
    }

    private fun installs(f: FunctionIR) = count(f.body) { it is HandleIR }
    private fun performs(f: FunctionIR) = count(f.body) { it is PerformOpIR }

    private fun assertElided(f: FunctionIR) {
        assertEquals(0, installs(f), "a handler install was emitted for ${f.name}: ${f.body}")
        assertEquals(0, performs(f), "an operation still goes through the handler chain in ${f.name}: ${f.body}")
    }

    private fun assertKept(f: FunctionIR, why: String) {
        assertTrue(installs(f) >= 1, "the install was elided although $why: ${f.body}")
    }

    @Test
    fun `one operation under its own handler installs nothing`() =
        assertElided(fn("let f = {} -> perform SystemTime in Time.monotonic {}", "f"))

    @Test
    fun `an operation whose argument is another operation of the same effect installs nothing`() =
        assertElided(fn("let f = {} -> perform SystemTime in Time.sleep { d = Time.monotonic {} }", "f"))

    @Test
    fun `a call to the stdlib wrapper of an operation installs nothing`() =
        // `monotonic` is `pub let monotonic = {} -> Time.monotonic {}`: the form users
        // write. A call to it IS the operation.
        assertElided(fn("let f = {} -> perform SystemTime in monotonic {}", "f"))

    @Test
    fun `a wrapper that passes its parameter on installs nothing`() =
        assertElided(fn("let f = { d } -> perform SystemTime in sleep { d = d }", "f"))

    @Test
    fun `a call to a function that does more than one operation keeps the install`() =
        assertKept(
            // `twice` performs the effect itself, in a body that is not a single operation.
            fn(
                """
                let twice: {} -> Duration <Time> = {} -> do
                  let a = Time.monotonic {}
                  Time.monotonic {}
                let f = {} -> perform SystemTime in twice {}
                """,
                "f",
            ),
            "the body calls a function whose type performs the effect and which is not a one-operation wrapper",
        )

    @Test
    fun `a call to a function that performs nothing does not keep the install`() =
        // `duration_zero` is `{} -> Duration`, no effect row: it cannot reach the handler.
        assertElided(fn("let f = {} -> perform SystemTime in Time.sleep { d = duration_zero {} }", "f"))

    @Test
    fun `a provider method that builds its arguments with a pure helper installs nothing`() =
        assertElided(fn(provider, "method"))

    @Test
    fun `a body that is not an operation keeps the install`() =
        assertKept(
            fn("let f = { b } -> perform SystemTime in (if b then Time.monotonic {} else Time.monotonic {})", "f"),
            "the body branches",
        )

    @Test
    fun `an operation that computes in Mezze keeps the install`() =
        assertKept(
            fn("let f = { m } -> perform Console in Log.log { level = Info, msg = m }", "f"),
            "the handler's operation calls a Mezze function before its native",
        )

    @Test
    fun `a handler with parameters keeps the install`() =
        assertKept(
            fn("let f = { t } -> perform FrozenTime { fixed = t } in Time.monotonic {}", "f"),
            "the handler carries a value",
        )

    // The shape every polyglot provider's methods have, and the case this exists for:
    // a method on the provider's own newtype, so the receiver has a CONCRETE type.
    private val provider = """
        use std::polyglot::core::{ Foreign }
        pub newtype Wrapped = Foreign
        impl Wrapped where {
          verb = { it } -> perform Runtime in Polyglot.check { on = it },
          attr = { it, name } -> perform Runtime in Polyglot.execute {
            on = Polyglot.eval_helper { ctx = it, source = "lambda o, n: getattr(o, n)" },
            args = [it, Polyglot.box_str { val = name, lang = "python" }],
          },
          method = { it, name, args } -> perform Runtime in Polyglot.execute {
            on = Polyglot.eval_helper { ctx = it, source = "lambda o, n, *a: getattr(o, n)(*a)" },
            args = seq::concat { xs = [it, Polyglot.box_str { val = name, lang = "python" }], ys = args },
          }
        }
    """.trimIndent()

    @Test
    fun `a provider method that buries one polyglot operation installs nothing`() =
        assertElided(fn(provider, "verb"))

    @Test
    fun `a provider method whose argument is built from other polyglot operations installs nothing`() =
        assertElided(fn(provider, "attr"))

    @Test
    fun `the same verb over an UNTYPED receiver keeps the install`() =
        assertKept(
            // `o` is a type variable here: the Polyglot effect is generic in its foreign
            // type, and a variable could stand for a function.
            fn("let f = { o } -> perform Runtime in Polyglot.check { on = o }", "f"),
            "the argument's type is a type variable",
        )

    // NOT COVERED HERE: the refusal for an argument whose type holds a function. The
    // stdlib has no parameterless, unscoped handler whose operation is a bare native
    // taking a callback, and user code cannot declare one.
}
